package com.hashloom.util;

import com.hashloom.repository.AppDataDirectory;
import com.hashloom.repository.ConfigManager;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.service.HardwareDetector.InferenceMode;
import com.hashloom.service.SigLIPInference;
import com.hashloom.service.SigLIPTestFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 階段 5-1 打包執行期路徑與外部資源載入適配測試：
 * <ul>
 *   <li>驗證 {@code %LOCALAPPDATA%\Hashloom} 解析、缺失回退與自動建立目錄，且絕不寫入安裝目錄。</li>
 *   <li>驗證 SigLIP 2 Vision / Text {@code .onnx} 模型與 {@code tokenizer.json} 於開發環境與打包安裝目錄（含
 *       {@code jpackage.app-path}、{@code app/*.jar}、{@code onnx/} 與 {@code tokenizer/} 子目錄）之解析相容性。</li>
 *   <li>驗證應用程式圖示於外部安裝目錄與 classpath 內建圖示間之載入優先序與回退機制。</li>
 * </ul>
 */
class RuntimePathsTest {

    @TempDir
    Path tempDir;

    @Test
    void appDataDirectoryUsesLocalAppDataAndFallsBackToUserHome() throws IOException {
        Path fakeLocalAppData = tempDir.resolve("FakeLocalAppData");
        Path fakeUserHome = tempDir.resolve("FakeUserHome");

        Path fromEnv = RuntimePaths.resolveAppDataDirectory(
                key -> "LOCALAPPDATA".equals(key) ? "  " + fakeLocalAppData + "  " : null,
                key -> "user.home".equals(key) ? fakeUserHome.toString() : null);
        assertEquals(fakeLocalAppData.resolve("Hashloom").toAbsolutePath().normalize(), fromEnv);
        assertFalse(Files.exists(fromEnv), "resolveAppDataDirectory must not create directories eagerly");

        Path created = RuntimePaths.ensureDirectoryExists(fromEnv);
        assertEquals(fromEnv, created);
        assertTrue(Files.isDirectory(created));

        Path fromFallback = RuntimePaths.resolveAppDataDirectory(
                key -> "   ",
                key -> "user.home".equals(key) ? fakeUserHome.toString() : null);
        assertEquals(
                fakeUserHome.resolve("AppData").resolve("Local").resolve("Hashloom").toAbsolutePath().normalize(),
                fromFallback);
    }

    @Test
    void databaseAndConfigAutoCreateInAppDataAndNeverWriteToInstallDirectory() throws IOException {
        Path installDir = Files.createDirectories(tempDir.resolve("ProgramFiles").resolve("Hashloom"));
        Path appDataDir = tempDir.resolve("LocalAppData").resolve("Hashloom");
        assertFalse(Files.exists(appDataDir));

        SQLiteConnection sqlite = SQLiteConnection.inDirectory(appDataDir);
        ConfigManager configManager = ConfigManager.inDirectory(appDataDir);

        sqlite.initialize();
        assertTrue(configManager.isFirstTime());

        assertTrue(Files.isDirectory(appDataDir));
        assertTrue(Files.isRegularFile(appDataDir.resolve(RuntimePaths.DATABASE_FILE_NAME)));
        assertTrue(Files.isRegularFile(appDataDir.resolve(RuntimePaths.CONFIG_FILE_NAME)));

        try (Stream<Path> installEntries = Files.list(installDir)) {
            assertEquals(0L, installEntries.count(), "Install directory must remain completely untouched");
        }

        // 驗證預設無參建構子一律指向 %LOCALAPPDATA%\Hashloom
        assertEquals(AppDataDirectory.resolveDefault().resolve(SQLiteConnection.DATABASE_FILE_NAME),
                new SQLiteConnection().getDatabaseFile());
        assertEquals(AppDataDirectory.resolveDefault().resolve(ConfigManager.CONFIG_FILE_NAME),
                new ConfigManager().getConfigFile());
    }

    @Test
    void packagedJpackageLayoutResolvesModelsEvenWhenWorkingDirectoryDiffersAndHasEmptyModelsDir() throws IOException {
        // 模擬安裝於 C:\Program Files\Hashloom（使用 tempDir 隔離），且透過開始功能表啟動時 workingDir 為無關目錄
        Path installDir = Files.createDirectories(tempDir.resolve("ProgramFiles").resolve("Hashloom"));
        Path launcherExe = installDir.resolve("Hashloom.exe");
        Path appJar = Files.createDirectories(installDir.resolve("app")).resolve("hashloom-0.1.0-SNAPSHOT.jar");
        Files.createFile(appJar);

        Path packagedModels = Files.createDirectories(installDir.resolve("models"));
        Path vision = Files.createFile(packagedModels.resolve("vision_model.onnx"));
        Path text = Files.createFile(packagedModels.resolve("text_model.onnx"));
        Path tokenizer = Files.createFile(packagedModels.resolve("tokenizer.json"));

        // 模擬 Start Menu 啟動時工作目錄不同，且工作目錄內有一個空的 models/ 資料夾
        Path unrelatedWorkingDir = Files.createDirectories(tempDir.resolve("StartMenuWorkDir"));
        Files.createDirectories(unrelatedWorkingDir.resolve("models"));

        Map<String, String> props = Map.of(
                RuntimePaths.JPACKAGE_APP_PATH_PROPERTY, launcherExe.toString(),
                "user.home", tempDir.resolve("Home").toString());

        assertEquals(
                installDir.toAbsolutePath().normalize(),
                RuntimePaths.resolveApplicationBaseDirectory(appJar, unrelatedWorkingDir, props::get));

        RuntimePaths.ResolvedModelPaths resolved = RuntimePaths.resolveDefaultModelPaths(
                appJar,
                unrelatedWorkingDir,
                key -> null,
                props::get);

        assertEquals(vision.toAbsolutePath().normalize(), resolved.visionModelPath());
        assertEquals(text.toAbsolutePath().normalize(), resolved.textModelPath());
        assertEquals(tokenizer.toAbsolutePath().normalize(), resolved.tokenizerPath());
    }

    @Test
    void packagedAppSubdirAndNestedOnnxTokenizerSubdirsAreResolvedViaCodeSourceJar() throws IOException {
        Path installDir = Files.createDirectories(tempDir.resolve("CustomInstall").resolve("Hashloom"));
        Path appDir = Files.createDirectories(installDir.resolve("app"));
        Path appJar = Files.createFile(appDir.resolve("hashloom.jar"));

        Path appModels = Files.createDirectories(appDir.resolve("models"));
        Path onnxDir = Files.createDirectories(appModels.resolve("onnx"));
        Path tokenizerDir = Files.createDirectories(appModels.resolve("tokenizer"));

        Path vision = Files.createFile(onnxDir.resolve("vision_model_fp16.onnx"));
        Path text = Files.createFile(onnxDir.resolve("siglip2_text.onnx"));
        Path tokenizer = Files.createFile(tokenizerDir.resolve("tokenizer.json"));

        Path unrelatedWorkingDir = Files.createDirectories(tempDir.resolve("OtherCwd"));

        RuntimePaths.ResolvedModelPaths resolved = RuntimePaths.resolveDefaultModelPaths(
                appJar,
                unrelatedWorkingDir,
                key -> null,
                key -> "user.home".equals(key) ? tempDir.resolve("Home").toString() : null);

        assertEquals(vision.toAbsolutePath().normalize(), resolved.visionModelPath());
        assertEquals(text.toAbsolutePath().normalize(), resolved.textModelPath());
        assertEquals(tokenizer.toAbsolutePath().normalize(), resolved.tokenizerPath());
    }

    @Test
    void devMavenTargetClassesLayoutResolvesProjectRootModels() throws IOException {
        Path projectRoot = Files.createDirectories(tempDir.resolve("DevProject"));
        Path targetClasses = Files.createDirectories(projectRoot.resolve("target").resolve("classes"));
        Path devModels = Files.createDirectories(projectRoot.resolve("models"));

        Path vision = Files.createFile(devModels.resolve("vision_model.onnx"));
        Path text = Files.createFile(devModels.resolve("text_model.onnx"));
        Path tokenizer = Files.createFile(devModels.resolve("tokenizer.json"));

        Path unrelatedWorkingDir = Files.createDirectories(tempDir.resolve("IdeOtherDir"));

        assertEquals(
                projectRoot.toAbsolutePath().normalize(),
                RuntimePaths.resolveApplicationBaseDirectory(targetClasses, unrelatedWorkingDir, key -> null));

        RuntimePaths.ResolvedModelPaths resolved = RuntimePaths.resolveDefaultModelPaths(
                targetClasses,
                unrelatedWorkingDir,
                key -> null,
                key -> "user.home".equals(key) ? tempDir.resolve("Home").toString() : null);

        assertEquals(vision.toAbsolutePath().normalize(), resolved.visionModelPath());
        assertEquals(text.toAbsolutePath().normalize(), resolved.textModelPath());
        assertEquals(tokenizer.toAbsolutePath().normalize(), resolved.tokenizerPath());
    }

    @Test
    void explicitModelsDirPropertyOverridesPackagedAndDevDirectories() throws IOException {
        Path installDir = Files.createDirectories(tempDir.resolve("Install"));
        Path installModels = Files.createDirectories(installDir.resolve("models"));
        Files.createFile(installModels.resolve("vision_model.onnx"));
        Files.createFile(installModels.resolve("text_model.onnx"));
        Files.createFile(installModels.resolve("tokenizer.json"));

        Path overrideModels = Files.createDirectories(tempDir.resolve("OverrideModels"));
        Path overrideVision = Files.createFile(overrideModels.resolve("vision_model.onnx"));
        Path overrideText = Files.createFile(overrideModels.resolve("text_model.onnx"));
        Path overrideTokenizer = Files.createFile(overrideModels.resolve("tokenizer.json"));

        Map<String, String> props = Map.of(
                RuntimePaths.APP_DIR_PROPERTY, installDir.toString(),
                RuntimePaths.MODELS_DIR_PROPERTY, overrideModels.toString());

        RuntimePaths.ResolvedModelPaths resolved = RuntimePaths.resolveDefaultModelPaths(
                null,
                installDir,
                key -> null,
                props::get);

        assertEquals(overrideVision.toAbsolutePath().normalize(), resolved.visionModelPath());
        assertEquals(overrideText.toAbsolutePath().normalize(), resolved.textModelPath());
        assertEquals(overrideTokenizer.toAbsolutePath().normalize(), resolved.tokenizerPath());
    }

    @Test
    void applicationIconPrefersExternalInstallDirIconAndFallsBackToClasspath() throws IOException {
        Path installDir = Files.createDirectories(tempDir.resolve("PackagedIconApp"));
        Path appJar = Files.createFile(Files.createDirectories(installDir.resolve("app")).resolve("hashloom.jar"));
        Path workDir = Files.createDirectories(tempDir.resolve("EmptyWorkDir"));

        // 無外部圖示時，必須回退至 classpath 內建圖示 /com/hashloom/icons/hashloom.png
        Optional<URL> classpathFallback = RuntimePaths.resolveApplicationIconUrl(
                appJar, workDir, key -> null, RuntimePaths.class);
        assertTrue(classpathFallback.isPresent(), "Bundled classpath icon must be present");
        assertTrue(classpathFallback.get().toExternalForm().endsWith(RuntimePaths.DEFAULT_ICON_CLASSPATH_RESOURCE));

        // 當安裝目錄存在 icons/hashloom.png 時，優先載入安裝目錄外部圖示
        Path externalIcon = Files.createFile(
                Files.createDirectories(installDir.resolve("icons")).resolve("hashloom.png"));
        Optional<URL> fromInstallDir = RuntimePaths.resolveApplicationIconUrl(
                appJar, workDir, key -> null, RuntimePaths.class);
        assertTrue(fromInstallDir.isPresent());
        assertEquals(externalIcon.toUri().toURL(), fromInstallDir.get());

        // 明確指定 -Dhashloom.icon.path 時最高優先
        Path overrideIcon = Files.createFile(tempDir.resolve("custom-icon.png"));
        Optional<URL> fromOverride = RuntimePaths.resolveApplicationIconUrl(
                appJar,
                workDir,
                key -> RuntimePaths.ICON_PATH_PROPERTY.equals(key) ? overrideIcon.toString() : null,
                RuntimePaths.class);
        assertTrue(fromOverride.isPresent());
        assertEquals(overrideIcon.toUri().toURL(), fromOverride.get());
    }

    @Test
    void defaultSigLipInferenceLoadsModelsFromPackagedInstallDirectory() throws Exception {
        Path installDir = Files.createDirectories(tempDir.resolve("PackagedSigLipApp"));
        Path modelsDir = Files.createDirectories(installDir.resolve("models"));
        SigLIPTestFixtures.writeVisionOnnxModel(modelsDir.resolve("vision_model.onnx"), 32, 8, "image_embeds", false);
        SigLIPTestFixtures.writeTextOnnxModel(modelsDir.resolve("text_model.onnx"), 64, 8, "text_embeds", false);
        SigLIPTestFixtures.writeHuggingFaceTokenizerJson(modelsDir.resolve("tokenizer.json"));

        String previousAppDir = System.getProperty(RuntimePaths.APP_DIR_PROPERTY);
        String previousModelsDir = System.getProperty(RuntimePaths.MODELS_DIR_PROPERTY);
        try {
            System.setProperty(RuntimePaths.APP_DIR_PROPERTY, installDir.toString());
            System.clearProperty(RuntimePaths.MODELS_DIR_PROPERTY);

            SigLIPInference.ModelPaths resolved = SigLIPInference.resolveDefaultModelPaths();
            assertEquals(modelsDir.resolve("vision_model.onnx").toAbsolutePath().normalize(), resolved.visionModelPath());
            assertEquals(modelsDir.resolve("text_model.onnx").toAbsolutePath().normalize(), resolved.textModelPath());
            assertEquals(modelsDir.resolve("tokenizer.json").toAbsolutePath().normalize(), resolved.tokenizerPath());

            try (SigLIPInference inference = new SigLIPInference()) {
                inference.loadSessions(InferenceMode.CPU);
                assertTrue(inference.isVisionSessionLoaded());
                assertTrue(inference.isTextSessionLoaded());
                assertTrue(inference.isTokenizerLoaded());
                assertEquals(8, inference.inferTextEmbedding("少女").length);
            }
        } finally {
            restoreSystemProperty(RuntimePaths.APP_DIR_PROPERTY, previousAppDir);
            restoreSystemProperty(RuntimePaths.MODELS_DIR_PROPERTY, previousModelsDir);
        }
    }

    private static void restoreSystemProperty(String key, String previousValue) {
        if (previousValue == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previousValue);
        }
    }
}
