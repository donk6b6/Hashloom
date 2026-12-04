package com.hashloom.service.impl;

import com.hashloom.model.FolderBinding;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ScanScope;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ConfigManager;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.AITaskScheduler;
import com.hashloom.service.ImageImport;
import com.hashloom.service.StartupService;
import com.hashloom.state.AIStatusState;
import javafx.application.Platform;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * StartupService 服務正式實作（對齊階段 2-4 與 4-3 全系統真實閉環規範）。
 *
 * <p>嚴格對齊 architecture.md 1.2、4.0 與 4.1 [入口 A]：
 * <ol>
 *   <li>以非同步背景執行緒執行增量掃描，絕不阻塞 JavaFX Application Thread。</li>
 *   <li>讀取 {@link ConfigManager} 已綁定資料夾清單與對應掃描範圍（{@code includeSubfolders}）。</li>
 *   <li>若資料夾不存在或外接磁碟未掛載，靜默略過且不刪除或修改 {@link ConfigManager} 綁定紀錄。</li>
 *   <li>依綁定範圍掃描支援格式圖片（JPEG、JPG、PNG、WEBP、JFIF，不分大小寫），比對 {@link BasicInfoRepo}
 *       既有 {@code FilePath} 過濾出新增圖片路徑並累計至待匯入清單。</li>
 *   <li>若待匯入清單數量 &gt; 0：透過 {@link Platform#runLater} 更新 {@link AIStatusState}
 *       顯示「偵測到新增圖片，正在背景計算」，並呼叫 {@link ImageImport#importFiles(List)} 寫入
 *       {@link BasicInfoRepo}（嚴禁修改 {@link ConfigManager}）。</li>
 *   <li>執行斷點與待處理任務檢查：確認 {@link BasicInfoRepo} 是否存在 {@code not yet} 或 {@code need update}，
 *       或「圖庫非空且 {@link TagDefRepo} 存在 {@code TextVector IS NULL} 之標籤」：
 *       <ul>
 *         <li>True：觸發 {@link AITaskScheduler#triggerAsync()}。</li>
 *         <li>False：透過 {@link Platform#runLater} 清除增量掃描提示並維持 {@code stay} 狀態。</li>
 *       </ul>
 *   </li>
 * </ol>
 */
public class StartupServiceImpl implements StartupService {

    public static final Set<String> SUPPORTED_EXTENSIONS = Set.of("jpeg", "jpg", "png", "webp", "jfif");

    private static final System.Logger LOGGER = System.getLogger(StartupServiceImpl.class.getName());
    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger(1);

    private final BasicInfoRepo basicInfoRepo;
    private final TagDefRepo tagDefRepo;
    private final ConfigManager configManager;
    private final ImageImport imageImport;
    private final AITaskScheduler aiTaskScheduler;
    private final AIStatusState aiStatusState;

    private final AtomicBoolean running = new AtomicBoolean(false);

    public StartupServiceImpl(
            BasicInfoRepo basicInfoRepo,
            TagDefRepo tagDefRepo,
            ConfigManager configManager,
            ImageImport imageImport,
            AITaskScheduler aiTaskScheduler,
            AIStatusState aiStatusState) {
        this.basicInfoRepo = Objects.requireNonNull(basicInfoRepo, "basicInfoRepo must not be null");
        this.tagDefRepo = Objects.requireNonNull(tagDefRepo, "tagDefRepo must not be null");
        this.configManager = Objects.requireNonNull(configManager, "configManager must not be null");
        this.imageImport = Objects.requireNonNull(imageImport, "imageImport must not be null");
        this.aiTaskScheduler = Objects.requireNonNull(aiTaskScheduler, "aiTaskScheduler must not be null");
        this.aiStatusState = Objects.requireNonNull(aiStatusState, "aiStatusState must not be null");
    }

    @Override
    public void runStartupScanAsync() {
        startScanAsync();
    }

    /**
     * 啟動非同步背景增量掃描與斷點檢查，回傳完成通知 Future（供協調與單元測試非阻塞等待完成）。
     */
    public CompletableFuture<Void> startScanAsync() {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        if (!running.compareAndSet(false, true)) {
            completion.complete(null);
            return completion;
        }

        Thread worker = new Thread(() -> {
            try {
                executeStartupScan();
                running.set(false);
                completion.complete(null);
            } catch (Throwable ex) {
                LOGGER.log(System.Logger.Level.ERROR, "Unexpected error during startup incremental scan", ex);
                dispatchToFx(aiStatusState::hideIncrementalScanNotice);
                running.set(false);
                completion.completeExceptionally(ex);
            } finally {
                running.set(false);
            }
        }, "hashloom-startup-scan-" + THREAD_SEQUENCE.getAndIncrement());
        worker.setDaemon(true);
        worker.start();
        return completion;
    }

    public boolean isRunning() {
        return running.get();
    }

    private void executeStartupScan() {
        List<FolderBinding> boundFolders = Files.exists(configManager.getConfigFile())
                ? configManager.getBoundFolders()
                : List.of();
        List<String> pendingImportPaths = collectIncrementalImagePaths(boundFolders);

        if (!pendingImportPaths.isEmpty()) {
            dispatchToFx(() -> aiStatusState.showIncrementalScanNotice(
                    AIStatusState.DEFAULT_INCREMENTAL_SCAN_MESSAGE));
            imageImport.importFiles(pendingImportPaths);
        }

        if (hasPendingAiTasks()) {
            aiTaskScheduler.triggerAsync();
        } else {
            dispatchToFx(aiStatusState::hideIncrementalScanNotice);
        }
    }

    private List<String> collectIncrementalImagePaths(List<FolderBinding> boundFolders) {
        if (boundFolders == null || boundFolders.isEmpty()) {
            return List.of();
        }

        Set<String> knownFileKeys = buildKnownFileKeys(basicInfoRepo.findAllFilePaths());
        List<String> pendingImportPaths = new ArrayList<>();

        for (FolderBinding binding : boundFolders) {
            if (binding == null) {
                continue;
            }
            Path directory = resolveExistingDirectory(binding.getFolderPath());
            if (directory == null) {
                // 路徑不存在或外接磁碟未掛載：靜默略過，絕不刪除或修改 ConfigManager 綁定紀錄
                continue;
            }

            boolean includeSubfolders = binding.getScanScope() == ScanScope.INCLUDE_SUBFOLDERS;
            List<Path> scannedFiles = scanSupportedImages(directory, includeSubfolders);
            for (Path candidate : scannedFiles) {
                Path normalizedFile = normalizeFilePath(candidate);
                String normalizedPathStr = normalizedFile.toString();
                String realKey = normalizedPathStr.toLowerCase(Locale.ROOT);
                String lexicalKey = pathComparisonKey(candidate.toString());

                if (!knownFileKeys.contains(realKey) && !knownFileKeys.contains(lexicalKey)) {
                    knownFileKeys.add(realKey);
                    knownFileKeys.add(lexicalKey);
                    pendingImportPaths.add(normalizedPathStr);
                }
            }
        }
        return pendingImportPaths;
    }

    /**
     * 對齊 architecture.md 4.1 步驟 5 [v2 修正]：
     * 確認 BasicInfoRepo 是否存在 not yet 或 need update 紀錄，或「圖庫非空且 TagDefRepo 存在 TextVector IS NULL 標籤」。
     */
    boolean hasPendingAiTasks() {
        if (basicInfoRepo.countByStatus(ImageStatus.NOT_YET) > 0) {
            return true;
        }
        if (basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE) > 0) {
            return true;
        }
        return !basicInfoRepo.isEmpty() && tagDefRepo.hasTagsWithoutTextVector();
    }

    /**
     * 確保背景執行緒對 AIStatusState JavaFX Observable Property 之寫入一律封裝於 Platform.runLater 內執行。
     */
    static void dispatchToFx(Runnable action) {
        Objects.requireNonNull(action, "action must not be null");
        if (Platform.isFxApplicationThread()) {
            action.run();
            return;
        }
        try {
            Platform.runLater(action);
        } catch (IllegalStateException toolkitNotInitialized) {
            // 純單元測試環境未初始化 JavaFX Toolkit 時之安全回退
            action.run();
        }
    }

    private static Set<String> buildKnownFileKeys(Set<String> existingPaths) {
        Set<String> keys = new HashSet<>();
        if (existingPaths == null || existingPaths.isEmpty()) {
            return keys;
        }
        for (String existingPath : existingPaths) {
            if (existingPath == null || existingPath.isBlank()) {
                continue;
            }
            String lexicalKey = pathComparisonKey(existingPath);
            if (!lexicalKey.isEmpty()) {
                keys.add(lexicalKey);
            }
            try {
                Path realPath = Paths.get(existingPath.strip()).toRealPath();
                keys.add(realPath.toString().toLowerCase(Locale.ROOT));
            } catch (IOException | InvalidPathException | SecurityException ignored) {
                // 既有紀錄之原始檔案可能暫時離線或不存在，保留字面正規化比對鍵即可
            }
        }
        return keys;
    }

    private static Path resolveExistingDirectory(String folderPath) {
        if (folderPath == null || folderPath.isBlank()) {
            return null;
        }
        try {
            Path path = Paths.get(folderPath.strip()).toAbsolutePath().normalize();
            if (!Files.isDirectory(path)) {
                return null;
            }
            try {
                return path.toRealPath();
            } catch (IOException | SecurityException ignored) {
                return path;
            }
        } catch (InvalidPathException | SecurityException ex) {
            return null;
        }
    }

    private static List<Path> scanSupportedImages(Path directory, boolean includeSubfolders) {
        int maxDepth = includeSubfolders ? Integer.MAX_VALUE : 1;
        List<Path> discovered = new ArrayList<>();
        try {
            Files.walkFileTree(
                    directory,
                    EnumSet.noneOf(FileVisitOption.class),
                    maxDepth,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (attrs.isRegularFile() && isSupportedImagePath(file)) {
                                discovered.add(file);
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            LOGGER.log(System.Logger.Level.DEBUG,
                                    "Skipping inaccessible path during startup scan: {0} ({1})",
                                    file, exc.getMessage());
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException ex) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "Failed to scan bound folder during startup: " + directory, ex);
        }
        discovered.sort(Comparator.comparing(path -> pathComparisonKey(path.toString())));
        return discovered;
    }

    static boolean isSupportedImagePath(Path path) {
        if (path == null) {
            return false;
        }
        Path fileName = path.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString();
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return false;
        }
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return SUPPORTED_EXTENSIONS.contains(ext);
    }

    private static Path normalizeFilePath(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath();
        } catch (IOException | SecurityException ignored) {
            return normalized;
        }
    }

    private static String pathComparisonKey(String filePath) {
        String trimmed = filePath == null ? "" : filePath.strip();
        if (trimmed.isEmpty()) {
            return "";
        }
        try {
            return Paths.get(trimmed).toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        } catch (InvalidPathException ex) {
            return trimmed.toLowerCase(Locale.ROOT);
        }
    }
}
