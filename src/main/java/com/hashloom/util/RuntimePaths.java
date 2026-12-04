package com.hashloom.util;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Hashloom 執行期路徑與外部資源定位工具（階段 5-1：開發環境與打包安裝目錄雙重相容）。
 *
 * <p>設計原則（對齊 PRD「原則 / 非破壞性儲存」與「安裝精靈」）：
 * <ul>
 *   <li>使用者資料（{@code hashloom.db}、{@code config.json}）一律固定讀寫於 {@code %LOCALAPPDATA%\Hashloom}，
 *       由系統自動建立目錄，絕不寫入受保護之應用程式安裝目錄（如 {@code C:\Program Files\Hashloom}）。</li>
 *   <li>外部唯讀資源（SigLIP 2 Vision / Text {@code .onnx} 模型、{@code tokenizer.json} 與應用程式圖示）
 *       同時相容開發環境（Maven {@code target/classes}、專案根目錄）與打包後安裝目錄結構
 *       （{@code jpackage.app-path}、{@code <installDir>\models}、{@code <installDir>\app\models}、
 *       {@code <installDir>\icons} 等），即使從 Windows 開始功能表捷徑啟動且工作目錄與安裝目錄不同，仍可正確定位。</li>
 * </ul>
 */
public final class RuntimePaths {

    public static final String APP_DIRECTORY_NAME = "Hashloom";
    public static final String DATABASE_FILE_NAME = "hashloom.db";
    public static final String CONFIG_FILE_NAME = "config.json";

    public static final String APP_DIR_PROPERTY = "hashloom.app.dir";
    public static final String MODELS_DIR_PROPERTY = "hashloom.models.dir";
    public static final String ICON_PATH_PROPERTY = "hashloom.icon.path";
    public static final String JPACKAGE_APP_PATH_PROPERTY = "jpackage.app-path";

    public static final String DEFAULT_ICON_CLASSPATH_RESOURCE = "/com/hashloom/icons/hashloom.png";
    public static final String TOKENIZER_FILE_NAME = "tokenizer.json";

    public static final List<String> VISION_MODEL_CANDIDATES = List.of(
            "vision_model.onnx",
            "vision_model_fp16.onnx",
            "vision_model_quantized.onnx",
            "siglip2_vision.onnx",
            "vision_encoder.onnx"
    );

    public static final List<String> TEXT_MODEL_CANDIDATES = List.of(
            "text_model.onnx",
            "text_model_fp16.onnx",
            "text_model_quantized.onnx",
            "siglip2_text.onnx",
            "text_encoder.onnx"
    );

    private static final List<String> ICON_RELATIVE_CANDIDATES = List.of(
            "icons/hashloom.png",
            "icons/app-icon.png",
            "icons/icon.png",
            "app/icons/hashloom.png",
            "app/icons/app-icon.png",
            "resources/icons/hashloom.png",
            "assets/icons/hashloom.png",
            "assets/hashloom.png",
            "hashloom.png",
            "app-icon.png"
    );

    private RuntimePaths() {
    }

    /**
     * SigLIP 2 模型與分詞器之解析結果。
     */
    public record ResolvedModelPaths(Path visionModelPath, Path textModelPath, Path tokenizerPath) {
        public ResolvedModelPaths {
            Objects.requireNonNull(visionModelPath, "visionModelPath must not be null");
            Objects.requireNonNull(textModelPath, "textModelPath must not be null");
            Objects.requireNonNull(tokenizerPath, "tokenizerPath must not be null");
        }
    }

    // ------------------------------------------------------------------ User data directory (%LOCALAPPDATA%\Hashloom)

    /**
     * 解析使用者資料目錄：{@code %LOCALAPPDATA%\Hashloom}；若環境變數缺失或無效則回退為
     * {@code {user.home}\AppData\Local\Hashloom}。本方法僅計算路徑，不建立目錄。
     */
    public static Path resolveAppDataDirectory() {
        return resolveAppDataDirectory(System::getenv, System::getProperty);
    }

    static Path resolveAppDataDirectory(
            Function<String, String> envLookup,
            Function<String, String> propertyLookup) {
        Objects.requireNonNull(envLookup, "envLookup must not be null");
        Objects.requireNonNull(propertyLookup, "propertyLookup must not be null");

        String localAppData = envLookup.apply("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            Path parsed = tryParsePath(localAppData);
            if (parsed != null) {
                return parsed.resolve(APP_DIRECTORY_NAME).toAbsolutePath().normalize();
            }
        }

        String userHome = propertyLookup.apply("user.home");
        Path homeBase = (userHome != null && !userHome.isBlank()) ? tryParsePath(userHome) : null;
        if (homeBase == null) {
            homeBase = Paths.get(".").toAbsolutePath().normalize();
        }
        return homeBase.resolve("AppData").resolve("Local").resolve(APP_DIRECTORY_NAME).toAbsolutePath().normalize();
    }

    /**
     * 解析並自動建立 {@code %LOCALAPPDATA%\Hashloom} 目錄。
     */
    public static Path ensureAppDataDirectory() throws IOException {
        return ensureDirectoryExists(resolveAppDataDirectory());
    }

    /**
     * 確保指定目錄存在（不存在時自動遞迴建立）。
     */
    public static Path ensureDirectoryExists(Path directory) throws IOException {
        Objects.requireNonNull(directory, "directory must not be null");
        Path normalized = directory.toAbsolutePath().normalize();
        Files.createDirectories(normalized);
        return normalized;
    }

    /**
     * 回傳預設 SQLite 資料庫檔案路徑：{@code %LOCALAPPDATA%\Hashloom\hashloom.db}。
     */
    public static Path resolveDatabaseFile() {
        return resolveAppDataDirectory().resolve(DATABASE_FILE_NAME);
    }

    /**
     * 回傳預設設定檔路徑：{@code %LOCALAPPDATA%\Hashloom\config.json}。
     */
    public static Path resolveConfigFile() {
        return resolveAppDataDirectory().resolve(CONFIG_FILE_NAME);
    }

    // ------------------------------------------------------------------ Application install / dev root resolution

    /**
     * 解析應用程式安裝根目錄（打包環境）或專案根目錄（開發環境）。
     */
    public static Path resolveApplicationBaseDirectory() {
        return resolveApplicationBaseDirectory(
                detectCodeSourcePath(RuntimePaths.class),
                currentWorkingDirectory(),
                System::getProperty);
    }

    static Path resolveApplicationBaseDirectory(
            Path codeSourcePath,
            Path workingDirectory,
            Function<String, String> propertyLookup) {
        Objects.requireNonNull(propertyLookup, "propertyLookup must not be null");

        Path configuredAppDir = tryParsePath(propertyLookup.apply(APP_DIR_PROPERTY));
        if (configuredAppDir != null) {
            return configuredAppDir.toAbsolutePath().normalize();
        }

        Path jpackageInstallDir = resolveJpackageInstallDirectory(propertyLookup);
        if (jpackageInstallDir != null) {
            return jpackageInstallDir;
        }

        Path fromCodeSource = inferBaseDirectoryFromCodeSource(codeSourcePath);
        if (fromCodeSource != null) {
            return fromCodeSource;
        }

        if (workingDirectory != null) {
            return workingDirectory.toAbsolutePath().normalize();
        }
        return currentWorkingDirectory();
    }

    /**
     * 依優先序收集外部唯讀資源搜尋根目錄（自動去重並保持優先順序）：
     * <ol>
     *   <li>{@code -Dhashloom.app.dir}（若明確指定）</li>
     *   <li>{@code jpackage.app-path} 所在安裝目錄（如 {@code C:\Program Files\Hashloom}）</li>
     *   <li>{@link CodeSource} 推導之安裝目錄／程式目錄（支援 {@code <installDir>\app\*.jar}、
     *       {@code <installDir>\lib\*.jar}、{@code <installDir>\*.jar} 與開發環境 {@code target/classes}）</li>
     *   <li>目前工作目錄（{@code user.dir}，相容開發環境）</li>
     * </ol>
     */
    public static List<Path> resolveResourceSearchRoots() {
        return resolveResourceSearchRoots(
                detectCodeSourcePath(RuntimePaths.class),
                currentWorkingDirectory(),
                System::getProperty);
    }

    static List<Path> resolveResourceSearchRoots(
            Path codeSourcePath,
            Path workingDirectory,
            Function<String, String> propertyLookup) {
        Objects.requireNonNull(propertyLookup, "propertyLookup must not be null");
        LinkedHashSet<Path> roots = new LinkedHashSet<>();

        addNormalized(roots, tryParsePath(propertyLookup.apply(APP_DIR_PROPERTY)));
        addNormalized(roots, resolveJpackageInstallDirectory(propertyLookup));

        if (codeSourcePath != null) {
            Path normalizedCode = codeSourcePath.toAbsolutePath().normalize();
            boolean isJarFile = isJarArchivePath(normalizedCode);
            Path codeDir = isJarFile ? normalizedCode.getParent() : normalizedCode;
            if (codeDir != null) {
                Path inferredBase = inferBaseDirectoryFromCodeSource(normalizedCode);
                // 若為打包結構 (<installDir>/app/hashloom.jar) 或 Maven 開發結構 (<project>/target/classes)，
                // 先加入推導出的根目錄 (<installDir> / <project>)，再加入 codeDir 與其上層目錄
                addNormalized(roots, inferredBase);
                addNormalized(roots, codeDir);
                addNormalized(roots, codeDir.getParent());
            }
        }

        addNormalized(roots, workingDirectory);
        if (roots.isEmpty()) {
            addNormalized(roots, currentWorkingDirectory());
        }
        return List.copyOf(roots);
    }

    // ------------------------------------------------------------------ SigLIP 2 model & tokenizer path resolution

    /**
     * 解析 SigLIP 2 Vision / Text {@code .onnx} 與 {@code tokenizer.json} 之候選搜尋目錄清單（依優先序）。
     */
    public static List<Path> resolveModelSearchDirectories() {
        return resolveModelSearchDirectories(
                detectCodeSourcePath(RuntimePaths.class),
                currentWorkingDirectory(),
                System::getenv,
                System::getProperty);
    }

    static List<Path> resolveModelSearchDirectories(
            Path codeSourcePath,
            Path workingDirectory,
            Function<String, String> envLookup,
            Function<String, String> propertyLookup) {
        Objects.requireNonNull(envLookup, "envLookup must not be null");
        Objects.requireNonNull(propertyLookup, "propertyLookup must not be null");

        LinkedHashSet<Path> candidates = new LinkedHashSet<>();

        Path configuredModelsDir = tryParsePath(propertyLookup.apply(MODELS_DIR_PROPERTY));
        addNormalized(candidates, configuredModelsDir);

        List<Path> roots = resolveResourceSearchRoots(codeSourcePath, workingDirectory, propertyLookup);
        for (Path root : roots) {
            addNormalized(candidates, root.resolve("models"));
            addNormalized(candidates, root.resolve("app").resolve("models"));
            addNormalized(candidates, root.resolve("resources").resolve("models"));
        }

        if (workingDirectory != null) {
            Path normalizedWorkDir = workingDirectory.toAbsolutePath().normalize();
            addNormalized(candidates, normalizedWorkDir.resolve("src").resolve("main").resolve("resources").resolve("models"));
        }

        Path appDataModelsDir = resolveAppDataDirectory(envLookup, propertyLookup).resolve("models");
        addNormalized(candidates, appDataModelsDir);

        return List.copyOf(candidates);
    }

    /**
     * 依預設執行期搜尋規則解析 SigLIP 2 Vision / Text {@code .onnx} 與 {@code tokenizer.json} 路徑。
     */
    public static ResolvedModelPaths resolveDefaultModelPaths() {
        return resolveDefaultModelPaths(
                detectCodeSourcePath(RuntimePaths.class),
                currentWorkingDirectory(),
                System::getenv,
                System::getProperty);
    }

    static ResolvedModelPaths resolveDefaultModelPaths(
            Path codeSourcePath,
            Path workingDirectory,
            Function<String, String> envLookup,
            Function<String, String> propertyLookup) {
        List<Path> candidateDirs = resolveModelSearchDirectories(
                codeSourcePath, workingDirectory, envLookup, propertyLookup);

        // 第一輪：優先選取同時具備 Vision、Text .onnx 與 tokenizer.json 之完整模型目錄（避免誤停在空的 models 資料夾）
        for (Path dir : candidateDirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            ResolvedModelPaths resolved = resolveModelPathsFromDirectory(dir);
            if (Files.isRegularFile(resolved.visionModelPath())
                    && Files.isRegularFile(resolved.textModelPath())
                    && Files.isRegularFile(resolved.tokenizerPath())) {
                return resolved;
            }
        }

        // 第二輪：若模型與分詞器分散於不同候選目錄或僅部分存在，則逐項挑出實際存在之檔案，其餘回退至最高優先既有目錄
        Path foundVision = null;
        Path foundText = null;
        Path foundTokenizer = null;
        Path firstExistingDir = null;

        for (Path dir : candidateDirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            if (firstExistingDir == null) {
                firstExistingDir = dir;
            }
            ResolvedModelPaths resolved = resolveModelPathsFromDirectory(dir);
            if (foundVision == null && Files.isRegularFile(resolved.visionModelPath())) {
                foundVision = resolved.visionModelPath();
            }
            if (foundText == null && Files.isRegularFile(resolved.textModelPath())) {
                foundText = resolved.textModelPath();
            }
            if (foundTokenizer == null && Files.isRegularFile(resolved.tokenizerPath())) {
                foundTokenizer = resolved.tokenizerPath();
            }
        }

        Path fallbackDir = firstExistingDir != null ? firstExistingDir : candidateDirs.get(0);
        ResolvedModelPaths fallback = resolveModelPathsFromDirectory(fallbackDir);
        return new ResolvedModelPaths(
                foundVision != null ? foundVision : fallback.visionModelPath(),
                foundText != null ? foundText : fallback.textModelPath(),
                foundTokenizer != null ? foundTokenizer : fallback.tokenizerPath());
    }

    /**
     * 於單一模型目錄內解析 Vision / Text {@code .onnx} 與 {@code tokenizer.json}（支援直接置放或置於 {@code onnx/}、{@code tokenizer/} 子目錄）。
     */
    public static ResolvedModelPaths resolveModelPathsFromDirectory(Path modelDirectory) {
        Objects.requireNonNull(modelDirectory, "modelDirectory must not be null");
        Path normalizedDir = modelDirectory.toAbsolutePath().normalize();
        Path visionPath = findCandidateModel(normalizedDir, VISION_MODEL_CANDIDATES, "vision_model.onnx");
        Path textPath = findCandidateModel(normalizedDir, TEXT_MODEL_CANDIDATES, "text_model.onnx");
        Path tokenizerPath = findCandidateTokenizer(normalizedDir);
        return new ResolvedModelPaths(visionPath, textPath, tokenizerPath);
    }

    private static Path findCandidateModel(Path baseDir, List<String> candidates, String defaultName) {
        for (String name : candidates) {
            Path direct = baseDir.resolve(name);
            if (Files.isRegularFile(direct)) {
                return direct;
            }
            Path nestedOnnx = baseDir.resolve("onnx").resolve(name);
            if (Files.isRegularFile(nestedOnnx)) {
                return nestedOnnx;
            }
        }
        return baseDir.resolve(defaultName);
    }

    private static Path findCandidateTokenizer(Path baseDir) {
        Path direct = baseDir.resolve(TOKENIZER_FILE_NAME);
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        Path nestedTokenizer = baseDir.resolve("tokenizer").resolve(TOKENIZER_FILE_NAME);
        if (Files.isRegularFile(nestedTokenizer)) {
            return nestedTokenizer;
        }
        Path nestedOnnx = baseDir.resolve("onnx").resolve(TOKENIZER_FILE_NAME);
        if (Files.isRegularFile(nestedOnnx)) {
            return nestedOnnx;
        }
        return direct;
    }

    // ------------------------------------------------------------------ Application icon resolution

    /**
     * 解析應用程式視窗圖示（PNG）之載入 {@link URL}：
     * 優先檢查 {@code -Dhashloom.icon.path} 與安裝／開發目錄相對路徑（{@code icons/hashloom.png} 等），
     * 若外部檔案不存在則自動回退至 classpath 內建圖示 {@value #DEFAULT_ICON_CLASSPATH_RESOURCE}。
     */
    public static Optional<URL> resolveApplicationIconUrl() {
        return resolveApplicationIconUrl(
                detectCodeSourcePath(RuntimePaths.class),
                currentWorkingDirectory(),
                System::getProperty,
                RuntimePaths.class);
    }

    static Optional<URL> resolveApplicationIconUrl(
            Path codeSourcePath,
            Path workingDirectory,
            Function<String, String> propertyLookup,
            Class<?> resourceAnchor) {
        Objects.requireNonNull(propertyLookup, "propertyLookup must not be null");
        Objects.requireNonNull(resourceAnchor, "resourceAnchor must not be null");

        Path configuredIcon = tryParsePath(propertyLookup.apply(ICON_PATH_PROPERTY));
        if (configuredIcon != null) {
            Path normalized = configuredIcon.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized)) {
                Optional<URL> fileUrl = toFileUrl(normalized);
                if (fileUrl.isPresent()) {
                    return fileUrl;
                }
            }
        }

        List<Path> roots = resolveResourceSearchRoots(codeSourcePath, workingDirectory, propertyLookup);
        for (Path root : roots) {
            for (String relative : ICON_RELATIVE_CANDIDATES) {
                Path candidate = root.resolve(relative).toAbsolutePath().normalize();
                if (Files.isRegularFile(candidate)) {
                    Optional<URL> fileUrl = toFileUrl(candidate);
                    if (fileUrl.isPresent()) {
                        return fileUrl;
                    }
                }
            }
        }

        URL classpathUrl = resourceAnchor.getResource(DEFAULT_ICON_CLASSPATH_RESOURCE);
        return Optional.ofNullable(classpathUrl);
    }

    // ------------------------------------------------------------------ Internal helpers

    static Path detectCodeSourcePath(Class<?> anchorClass) {
        try {
            CodeSource codeSource = anchorClass.getProtectionDomain().getCodeSource();
            if (codeSource != null && codeSource.getLocation() != null) {
                return Paths.get(codeSource.getLocation().toURI()).toAbsolutePath().normalize();
            }
        } catch (URISyntaxException | RuntimeException ignored) {
            // 忽略執行期 CodeSource 無法轉為本地路徑之情境
        }
        return null;
    }

    private static Path resolveJpackageInstallDirectory(Function<String, String> propertyLookup) {
        Path appExecutable = tryParsePath(propertyLookup.apply(JPACKAGE_APP_PATH_PROPERTY));
        if (appExecutable == null) {
            return null;
        }
        Path normalized = appExecutable.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        return parent != null ? parent : normalized;
    }

    private static Path inferBaseDirectoryFromCodeSource(Path codeSourcePath) {
        if (codeSourcePath == null) {
            return null;
        }
        Path normalized = codeSourcePath.toAbsolutePath().normalize();
        if (isJarArchivePath(normalized)) {
            Path jarDir = normalized.getParent();
            if (jarDir == null) {
                return null;
            }
            Path jarDirName = jarDir.getFileName();
            if (jarDirName != null) {
                String dirName = jarDirName.toString();
                if ("app".equalsIgnoreCase(dirName) || "lib".equalsIgnoreCase(dirName)) {
                    Path installDir = jarDir.getParent();
                    if (installDir != null) {
                        return installDir;
                    }
                }
            }
            return jarDir;
        }

        // Maven / IDE 開發環境：<project>/target/classes 或 <project>/target/test-classes
        Path leaf = normalized.getFileName();
        Path parent = normalized.getParent();
        if (leaf != null && parent != null && parent.getFileName() != null) {
            String leafName = leaf.toString();
            String parentName = parent.getFileName().toString();
            if (("classes".equalsIgnoreCase(leafName) || "test-classes".equalsIgnoreCase(leafName))
                    && "target".equalsIgnoreCase(parentName)) {
                Path projectRoot = parent.getParent();
                if (projectRoot != null) {
                    return projectRoot;
                }
            }
        }
        return normalized;
    }

    private static boolean isJarArchivePath(Path path) {
        if (Files.isDirectory(path)) {
            return false;
        }
        if (Files.isRegularFile(path)) {
            return true;
        }
        Path fileName = path.getFileName();
        return fileName != null && fileName.toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar");
    }

    private static Path currentWorkingDirectory() {
        String userDir = System.getProperty("user.dir");
        Path parsed = tryParsePath(userDir);
        return parsed != null ? parsed.toAbsolutePath().normalize() : Paths.get(".").toAbsolutePath().normalize();
    }

    private static Path tryParsePath(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Paths.get(raw.strip());
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    private static void addNormalized(LinkedHashSet<Path> target, Path candidate) {
        if (candidate != null) {
            target.add(candidate.toAbsolutePath().normalize());
        }
    }

    private static Optional<URL> toFileUrl(Path path) {
        try {
            return Optional.of(path.toUri().toURL());
        } catch (MalformedURLException ignored) {
            return Optional.empty();
        }
    }
}
