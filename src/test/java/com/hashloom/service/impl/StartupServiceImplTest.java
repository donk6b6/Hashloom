package com.hashloom.service.impl;

import com.hashloom.model.FolderBinding;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ScanScope;
import com.hashloom.model.SystemStatus;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ConfigManager;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.AITaskScheduler;
import com.hashloom.service.GetEXIF;
import com.hashloom.service.GetHash;
import com.hashloom.service.HashTool;
import com.hashloom.service.ImageImport;
import com.hashloom.service.TestImageFixtures;
import com.hashloom.state.AIStatusState;
import javafx.application.Platform;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 StartupServiceImpl（階段 2-4 背景增量掃描、斷點檢查與 Platform.runLater 保護）。
 */
class StartupServiceImplTest {

    @TempDir
    Path tempDir;

    private BasicInfoRepo basicInfoRepo;
    private TagDefRepo tagDefRepo;
    private ConfigManager configManager;
    private GetHash getHash;
    private ImageImportImpl realImageImport;
    private AIStatusState statusState;
    private RecordingScheduler recordingScheduler;

    @BeforeAll
    static void initFxToolkit() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        try {
            Platform.startup(latch::countDown);
        } catch (IllegalStateException alreadyStarted) {
            latch.countDown();
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS), "JavaFX Toolkit 啟動逾時");
    }

    @BeforeEach
    void setUp() {
        Path appData = tempDir.resolve("appdata");
        SQLiteConnection sqliteConnection = SQLiteConnection.inDirectory(appData);
        sqliteConnection.initialize();
        this.basicInfoRepo = new BasicInfoRepo(sqliteConnection);
        this.tagDefRepo = new TagDefRepo(sqliteConnection);
        this.configManager = ConfigManager.inDirectory(appData);
        this.getHash = new GetHash(new HashTool());
        this.realImageImport = new ImageImportImpl(new GetEXIF(), getHash, basicInfoRepo, configManager);
        this.statusState = new AIStatusState();
        this.recordingScheduler = new RecordingScheduler(statusState);
    }

    @Test
    void missingOrUnmountedFolders_areSilentlySkippedAndRetainedInConfigJson() throws Exception {
        Path missingFolder = tempDir.resolve("UnmountedExternalDrive/Illustrations");
        Path existingEmptyFolder = Files.createDirectories(tempDir.resolve("ExistingEmpty"));

        configManager.setFirstTime(false);
        configManager.addBoundFolder(missingFolder.toString(), true);
        configManager.addBoundFolder(existingEmptyFolder.toString(), false);

        List<FolderBinding> expectedBindings = configManager.getBoundFolders();
        assertEquals(2, expectedBindings.size());
        byte[] configBytesBefore = Files.readAllBytes(configManager.getConfigFile());

        AtomicReference<Thread> scanWorkerThread = new AtomicReference<>();
        ImageImport observingImport = new DelegatingImageImport(realImageImport) {
            @Override
            public List<ImageInfo> importFiles(List<String> filePaths) {
                scanWorkerThread.set(Thread.currentThread());
                return super.importFiles(filePaths);
            }
        };

        StartupServiceImpl startupService = new StartupServiceImpl(
                basicInfoRepo, tagDefRepo, configManager, observingImport, recordingScheduler, statusState);

        // 驗證於 JavaFX Application Thread 呼叫 runStartupScanAsync 不阻塞且不拋例外
        AtomicReference<Thread> fxCallerThread = new AtomicReference<>();
        runOnFxAndWait(() -> {
            fxCallerThread.set(Thread.currentThread());
            startupService.startScanAsync();
            return null;
        });

        awaitScanIdle(startupService);
        flushFxQueue();

        assertEquals(expectedBindings, configManager.getBoundFolders(), "不存在或未掛載資料夾之綁定紀錄必須完整保留");
        assertArrayEquals(configBytesBefore, Files.readAllBytes(configManager.getConfigFile()),
                "StartupService 嚴禁修改 config.json");
        assertEquals(0L, basicInfoRepo.count());
        assertEquals(0, recordingScheduler.getTriggerCount());
        assertFalse(statusState.isIncrementalScanNoticeVisible());
        assertEquals(SystemStatus.STAY, statusState.getStatus());
        assertTrue(fxCallerThread.get() != null && scanWorkerThread.get() == null,
                "無新增圖片時不應呼叫 importFiles");
    }

    @Test
    void incrementalScan_detectsNewSupportedImages_callsImportFilesWithoutTouchingConfig_andTriggersScheduler()
            throws Exception {
        Path folderCurrentOnly = Files.createDirectories(tempDir.resolve("BoundCurrent"));
        Path ignoredSub = Files.createDirectories(folderCurrentOnly.resolve("SubIgnored"));
        Path folderRecursive = Files.createDirectories(tempDir.resolve("BoundRecursive"));
        Path nestedSub = Files.createDirectories(folderRecursive.resolve("Nested/Deep"));

        // 預先匯入 1 張既有圖片並標記為 done
        Path existingDoneImg = TestImageFixtures.writePng(folderCurrentOnly.resolve("already_in_db.png"), 200, 150, Color.BLUE);
        List<ImageInfo> initialImported = realImageImport.importFolder(folderCurrentOnly, false);
        assertEquals(1, initialImported.size());
        String existingHash = initialImported.get(0).getImageHash();
        assertTrue(basicInfoRepo.updateStatus(existingHash, ImageStatus.DONE));

        // 綁定第二個含子資料夾之目錄，並將 isFirstTime 設為 0
        configManager.addBoundFolder(folderRecursive.toString(), true);
        configManager.setFirstTime(false);

        // 新增支援格式圖片（涵蓋 JPG、JPEG、PNG、WEBP、JFIF 大小寫）與應被忽略之項目
        TestImageFixtures.writeJpeg(folderCurrentOnly.resolve("new1.JPG"), 320, 240, Color.RED);
        TestImageFixtures.writeJpeg(ignoredSub.resolve("must_not_scan.jpeg"), 320, 240, Color.ORANGE);
        Files.writeString(folderCurrentOnly.resolve("notes.txt"), "ignore text");
        Files.writeString(folderCurrentOnly.resolve("anim.gif"), "GIF89a");

        TestImageFixtures.writeJpeg(folderRecursive.resolve("new2.JePg".replace("JePg", "JpEg")), 400, 300, Color.GREEN);
        TestImageFixtures.writeWebpVp8l(nestedSub.resolve("new3.WeBp"), 256, 128);
        TestImageFixtures.writeJpeg(nestedSub.resolve("new4.JfIf"), 500, 400, Color.CYAN);

        // 快照掃描前之 config.json 原始位元組與修改時間
        Path configFile = configManager.getConfigFile();
        byte[] configBytesBefore = Files.readAllBytes(configFile);
        FileTime configMtimeBefore = Files.getLastModifiedTime(configFile);

        AtomicInteger importFilesCallCount = new AtomicInteger(0);
        AtomicInteger importFolderCallCount = new AtomicInteger(0);
        List<String> capturedImportFilesArgs = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<Thread> importWorkerThread = new AtomicReference<>();

        ImageImport spyImageImport = new DelegatingImageImport(realImageImport) {
            @Override
            public List<ImageInfo> importFolder(String folderPath, ScanScope scanScope) {
                importFolderCallCount.incrementAndGet();
                return super.importFolder(folderPath, scanScope);
            }

            @Override
            public List<ImageInfo> importFiles(List<String> filePaths) {
                importFilesCallCount.incrementAndGet();
                capturedImportFilesArgs.addAll(filePaths);
                importWorkerThread.set(Thread.currentThread());
                return super.importFiles(filePaths);
            }
        };

        List<String> observedMessages = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean allStateMutationsOnFxThread = new AtomicBoolean(true);

        runOnFxAndWait(() -> {
            statusState.incrementalScanNoticeVisibleProperty().addListener((obs, oldVal, newVal) -> {
                if (!Platform.isFxApplicationThread()) {
                    allStateMutationsOnFxThread.set(false);
                }
                if (Boolean.TRUE.equals(newVal)) {
                    observedMessages.add(statusState.getIncrementalScanMessage());
                }
            });
            return null;
        });

        StartupServiceImpl startupService = new StartupServiceImpl(
                basicInfoRepo, tagDefRepo, configManager, spyImageImport, recordingScheduler, statusState);

        startupService.startScanAsync().get(10, TimeUnit.SECONDS);
        flushFxQueue();

        // 1. 驗證非同步背景執行緒執行（非 JavaFX UI 執行緒）
        assertNotEquals("JavaFX Application Thread", importWorkerThread.get().getName());
        assertFalse(Platform.isFxApplicationThread());

        // 2. 驗證僅呼叫 importFiles（傳入 4 張新圖，略過既有圖片、CURRENT_FOLDER_ONLY 子目錄與非支援副檔名），絕不呼叫 importFolder
        assertEquals(1, importFilesCallCount.get());
        assertEquals(0, importFolderCallCount.get());
        assertEquals(4, capturedImportFilesArgs.size());

        // 3. 驗證寫入 BasicInfoRepo（既有 1 張維持 done + 新增 4 張為 not yet = 共 5 張），且完全不修改 config.json
        assertEquals(5L, basicInfoRepo.count());
        assertEquals(1L, basicInfoRepo.countByStatus(ImageStatus.DONE));
        assertEquals(4L, basicInfoRepo.countByStatus(ImageStatus.NOT_YET));
        assertEquals(ImageStatus.DONE, basicInfoRepo.findByImageHash(existingHash).orElseThrow().getStatus());
        assertArrayEquals(configBytesBefore, Files.readAllBytes(configFile), "增量掃描嚴禁修改 config.json 內容");
        assertEquals(configMtimeBefore, Files.getLastModifiedTime(configFile), "增量掃描嚴禁重寫 config.json 檔案");

        // 4. 驗證 AIStatusState 透過 Platform.runLater 顯示增量提示，並觸發 AITaskScheduler
        assertTrue(allStateMutationsOnFxThread.get(), "AIStatusState 屬性變更必須於 JavaFX Application Thread 執行");
        assertEquals(List.of(AIStatusState.DEFAULT_INCREMENTAL_SCAN_MESSAGE), observedMessages);
        assertTrue(statusState.isIncrementalScanNoticeVisible());
        assertEquals("偵測到新增圖片，正在背景計算", statusState.getIncrementalScanMessage());
        assertEquals(1, recordingScheduler.getTriggerCount(), "存在 not yet 新圖時應觸發 AITaskScheduler");
    }

    @Test
    void duplicateSha256OrNoPendingTasks_doesNotTriggerSchedulerAndClearsIncrementalNotice() throws Exception {
        Path folderPrimary = Files.createDirectories(tempDir.resolve("PrimaryLib"));
        Path folderMirror = Files.createDirectories(tempDir.resolve("MirrorLib"));

        Path originalImg = TestImageFixtures.writePng(folderPrimary.resolve("origin.png"), 240, 180, Color.MAGENTA);
        List<ImageInfo> imported = realImageImport.importFolder(folderPrimary, false);
        assertEquals(1, imported.size());
        assertTrue(basicInfoRepo.updateStatus(imported.get(0).getImageHash(), ImageStatus.DONE));

        // 確保 TagDef 內所有標籤皆已完成文字向量計算（無待算標籤向量）
        TagInfo tag = tagDefRepo.insertTag("少女", true).orElseThrow();
        assertTrue(tagDefRepo.updateTextVector(tag.getTagId(), new float[]{0.6f, 0.8f}));

        // 在第二個綁定資料夾放入內容完全相同（相同 SHA-256）、檔名不同之圖片複本
        Path duplicateCopy = folderMirror.resolve("copied_origin.png");
        Files.copy(originalImg, duplicateCopy);

        configManager.addBoundFolder(folderMirror.toString(), false);
        configManager.setFirstTime(false);

        List<Boolean> visibilityTransitions = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean allMutationsOnFx = new AtomicBoolean(true);

        runOnFxAndWait(() -> {
            statusState.incrementalScanNoticeVisibleProperty().addListener((obs, oldVal, newVal) -> {
                if (!Platform.isFxApplicationThread()) {
                    allMutationsOnFx.set(false);
                }
                visibilityTransitions.add(newVal);
            });
            return null;
        });

        StartupServiceImpl startupService = new StartupServiceImpl(
                basicInfoRepo, tagDefRepo, configManager, realImageImport, recordingScheduler, statusState);

        startupService.startScanAsync().get(10, TimeUnit.SECONDS);
        flushFxQueue();

        // 發現新路徑時曾短暫顯示提示，但因重複 SHA-256 被 INSERT OR IGNORE 略過且無其他待算任務，最終清除提示並維持 stay
        assertTrue(allMutationsOnFx.get(), "顯示與清除增量掃描提示皆必須封裝於 Platform.runLater 內執行");
        assertEquals(List.of(Boolean.TRUE, Boolean.FALSE), visibilityTransitions,
                "應先顯示增量掃描提示，確認無實際待算任務後自動清除提示");
        assertEquals(1L, basicInfoRepo.count(), "重複 SHA-256 圖片應以 INSERT OR IGNORE 略過");
        assertEquals(1L, basicInfoRepo.countByStatus(ImageStatus.DONE), "既有 done 狀態絕不可被重置");
        assertEquals(0, recordingScheduler.getTriggerCount(), "無待算任務時不應觸發 AITaskScheduler");
        assertFalse(statusState.isIncrementalScanNoticeVisible());
        assertEquals("", statusState.getIncrementalScanMessage());
        assertEquals(SystemStatus.STAY, statusState.getStatus());
    }

    @Test
    void breakpointCheck_coversNotYet_NeedUpdate_andNonEmptyLibraryWithNullTagVector_whileIgnoringEmptyLibrary()
            throws Exception {
        configManager.setFirstTime(false);

        // 情境 0：圖庫為空 + TagDef 存在 TextVector IS NULL 預設標籤 -> 不觸發 AITaskScheduler
        TagInfo defaultTag = tagDefRepo.insertTag("風景", true).orElseThrow();
        assertTrue(tagDefRepo.hasTagsWithoutTextVector());
        assertTrue(basicInfoRepo.isEmpty());

        StartupServiceImpl startupService = new StartupServiceImpl(
                basicInfoRepo, tagDefRepo, configManager, realImageImport, recordingScheduler, statusState);

        startupService.startScanAsync().get(10, TimeUnit.SECONDS);
        flushFxQueue();
        assertEquals(0, recordingScheduler.getTriggerCount(), "空圖庫即使有空向量預設標籤亦不應觸發排程");
        assertEquals(SystemStatus.STAY, statusState.getStatus());

        // 將預設標籤補上向量，後續逐一獨立驗證三種斷點續算觸發條件
        assertTrue(tagDefRepo.updateTextVector(defaultTag.getTagId(), new float[]{1.0f, 0.0f}));
        assertFalse(tagDefRepo.hasTagsWithoutTextVector());

        // 情境 1：BasicInfoRepo 存在 Status = 'not yet' 紀錄 -> 觸發 AITaskScheduler
        ImageInfo resumeImg = new ImageInfo(
                "hash-breakpoint-001",
                null,
                null,
                tempDir.resolve("virtual_1.jpg").toString(),
                LocalDateTime.of(2026, 5, 1, 10, 0),
                800,
                600,
                ImageStatus.NOT_YET);
        assertTrue(basicInfoRepo.insertIgnore(resumeImg));

        startupService.startScanAsync().get(10, TimeUnit.SECONDS);
        assertEquals(1, recordingScheduler.getTriggerCount(), "存在 not yet 紀錄時必須觸發斷點續算");

        // 情境 2：BasicInfoRepo 存在 Status = 'need update' 紀錄 -> 觸發 AITaskScheduler
        assertTrue(basicInfoRepo.updateStatus("hash-breakpoint-001", ImageStatus.NEED_UPDATE));
        startupService.startScanAsync().get(10, TimeUnit.SECONDS);
        assertEquals(2, recordingScheduler.getTriggerCount(), "存在 need update 紀錄時必須觸發斷點續算");

        // 對照檢查：圖片轉為 done 且無空向量標籤 -> 不觸發 AITaskScheduler
        assertTrue(basicInfoRepo.updateStatus("hash-breakpoint-001", ImageStatus.DONE));
        startupService.startScanAsync().get(10, TimeUnit.SECONDS);
        assertEquals(2, recordingScheduler.getTriggerCount(), "全數 done 且無空向量標籤時不應觸發排程");

        // 情境 3：圖庫非空（僅有 done 圖片）+ TagDefRepo 存在 TextVector IS NULL 之新標籤 -> 觸發 AITaskScheduler
        assertTrue(tagDefRepo.insertTag("夜景", false).isPresent());
        assertTrue(tagDefRepo.hasTagsWithoutTextVector());
        startupService.startScanAsync().get(10, TimeUnit.SECONDS);
        assertEquals(3, recordingScheduler.getTriggerCount(), "圖庫非空且存在 TextVector IS NULL 標籤時必須觸發排程");
    }

    private static void awaitScanIdle(StartupServiceImpl startupService) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (startupService.isRunning() && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertFalse(startupService.isRunning(), "StartupService 背景掃描逾時未結束");
    }

    private static <T> T runOnFxAndWait(Callable<T> action) throws Exception {
        if (Platform.isFxApplicationThread()) {
            return action.call();
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Platform.runLater(() -> {
            try {
                result.set(action.call());
            } catch (Throwable ex) {
                error.set(ex);
            } finally {
                latch.countDown();
            }
        });
        assertTrue(latch.await(10, TimeUnit.SECONDS), "等待 JavaFX Application Thread 逾時");
        if (error.get() != null) {
            if (error.get() instanceof Exception ex) {
                throw ex;
            }
            if (error.get() instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(error.get());
        }
        return result.get();
    }

    private static void flushFxQueue() throws Exception {
        runOnFxAndWait(() -> null);
    }

    private static final class RecordingScheduler implements AITaskScheduler {
        private final AIStatusState statusState;
        private final AtomicInteger triggerCount = new AtomicInteger(0);

        private RecordingScheduler(AIStatusState statusState) {
            this.statusState = statusState;
        }

        @Override
        public void triggerAsync() {
            triggerCount.incrementAndGet();
        }

        @Override
        public boolean isRunning() {
            return false;
        }

        @Override
        public AIStatusState getStatusState() {
            return statusState;
        }

        int getTriggerCount() {
            return triggerCount.get();
        }
    }

    private static class DelegatingImageImport implements ImageImport {
        private final ImageImport delegate;

        private DelegatingImageImport(ImageImport delegate) {
            this.delegate = delegate;
        }

        @Override
        public int countSupportedImages(String folderPath, ScanScope scanScope) {
            return delegate.countSupportedImages(folderPath, scanScope);
        }

        @Override
        public List<ImageInfo> importFolder(String folderPath, ScanScope scanScope) {
            return delegate.importFolder(folderPath, scanScope);
        }

        @Override
        public List<ImageInfo> importFiles(List<String> filePaths) {
            return delegate.importFiles(filePaths);
        }
    }
}
