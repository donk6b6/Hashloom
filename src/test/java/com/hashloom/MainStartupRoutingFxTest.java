package com.hashloom;

import com.hashloom.model.AppSettings;
import com.hashloom.model.FolderBinding;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ScanScope;
import com.hashloom.model.SortMode;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ConfigManager;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.service.AITaskScheduler;
import com.hashloom.service.Setting;
import com.hashloom.service.Sort;
import com.hashloom.service.StartupService;
import com.hashloom.service.TagUpdate;
import com.hashloom.service.TestImageFixtures;
import com.hashloom.service.impl.AITaskSchedulerImpl;
import com.hashloom.service.impl.DisplayHelperImpl;
import com.hashloom.service.impl.ImageImportImpl;
import com.hashloom.service.impl.Modifier4IMGImpl;
import com.hashloom.service.impl.SearchImpl;
import com.hashloom.service.impl.SettingImpl;
import com.hashloom.service.impl.SortImpl;
import com.hashloom.service.impl.StartupServiceImpl;
import com.hashloom.service.impl.TagUpdateImpl;
import com.hashloom.state.AIStatusState;
import com.hashloom.ui.controller.GuidanceController;
import com.hashloom.ui.controller.SettingController;
import com.hashloom.ui.controller.SortedController;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.stage.Stage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證階段 4-3 服務組裝入口（ServiceContainer）與 Main.java 真實啟動協調順序與分流：
 * - Part 2～4-2 全部 9 個 Service 皆組裝為真實實作（零 Mock Stub 殘留）
 * - 嚴格啟動呼叫順序：SQLiteConnection 建表 -> TagUpdate.initDefaultTags() -> Setting.isFirstTime()
 *   -> 非首次啟動非同步觸發 StartupService [入口 A] -> Sort.isLibraryEmpty()
 * - 首次啟動／非首次啟動 × 空庫／非空庫 四種組合分流、Guidance 關閉更新 isFirstTime = 0、SettingController 真實持久化
 * - 非首次啟動非同步觸發 StartupServiceImpl 增量掃描與 Sorted 橫幅同步
 */
class MainStartupRoutingFxTest {

    @TempDir
    Path tempDir;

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

    @Test
    void serviceContainer_wiresAllNineRealServices_andMainHasNoDirectRepositoryDependencies() {
        Path appData = tempDir.resolve("container-check");
        ServiceContainer container = ServiceContainer.createInDirectory(appData);
        try {
            // 驗證 SQLite WAL 資料庫已初始化且四張資料表齊備
            assertTrue(Files.exists(container.getSqliteConnection().getDatabaseFile()));
            String journalMode = container.getSqliteConnection().withConnection(conn -> {
                try (Statement stmt = conn.createStatement();
                     ResultSet rs = stmt.executeQuery("PRAGMA journal_mode")) {
                    return rs.next() ? rs.getString(1) : "";
                }
            });
            assertEquals("wal", journalMode.toLowerCase());

            // 驗證全部 9 個 Service 皆為正式真實實作（零 Mock 殘留）
            assertInstanceOf(SettingImpl.class, container.getSettingService());
            assertInstanceOf(ImageImportImpl.class, container.getImageImportService());
            assertInstanceOf(SortImpl.class, container.getSortService());
            assertInstanceOf(DisplayHelperImpl.class, container.getDisplayHelper());
            assertInstanceOf(StartupServiceImpl.class, container.getStartupService());
            assertInstanceOf(TagUpdateImpl.class, container.getTagUpdateService());
            assertInstanceOf(AITaskSchedulerImpl.class, container.getAiTaskScheduler());
            assertInstanceOf(SearchImpl.class, container.getSearchService());
            assertInstanceOf(Modifier4IMGImpl.class, container.getModifier4IMGService());
        } finally {
            container.shutdown();
        }

        // 驗證 Main.java 遵守分層約束：不直接依賴任何 Repository 類別（如 BasicInfoRepo、ConfigManager）
        for (Field field : Main.class.getDeclaredFields()) {
            assertFalse(field.getType().getName().startsWith("com.hashloom.repository."),
                    "Main 不可直接持有 Repository 欄位：" + field.getName());
        }
        for (Method method : Main.class.getDeclaredMethods()) {
            assertFalse(method.getReturnType().getName().startsWith("com.hashloom.repository."),
                    "Main 方法不可回傳 Repository 型別：" + method.getName());
            for (Class<?> param : method.getParameterTypes()) {
                assertFalse(param.getName().startsWith("com.hashloom.repository."),
                        "Main 方法參數不可直接依賴 Repository 型別：" + method.getName());
            }
        }
    }

    @Test
    void nonFirstTimeStartup_strictlyFollowsExactArchitectureStartupSequence() throws Exception {
        Path appData = tempDir.resolve("sequence-order");
        List<String> recordedSteps = Collections.synchronizedList(new ArrayList<>());

        SQLiteConnection tracingSqlite = new SQLiteConnection(appData.resolve(SQLiteConnection.DATABASE_FILE_NAME)) {
            @Override
            public void initialize() {
                recordedSteps.add("1:SQLiteConnection.initialize");
                super.initialize();
            }
        };
        ConfigManager configManager = ConfigManager.inDirectory(appData);
        configManager.setFirstTime(false);

        BasicInfoRepo basicInfoRepo = new BasicInfoRepo(tracingSqlite);
        com.hashloom.repository.TagDefRepo tagDefRepo = new com.hashloom.repository.TagDefRepo(tracingSqlite);
        com.hashloom.repository.ImageTagRepo imageTagRepo = new com.hashloom.repository.ImageTagRepo(tracingSqlite);
        com.hashloom.repository.EmbeddingRepo embeddingRepo = new com.hashloom.repository.EmbeddingRepo(tracingSqlite);
        AIStatusState statusState = new AIStatusState();

        Setting realSetting = new SettingImpl(configManager);
        Setting tracingSetting = new Setting() {
            @Override
            public boolean isFirstTime() {
                recordedSteps.add("3:Setting.isFirstTime");
                return realSetting.isFirstTime();
            }

            @Override
            public void markFirstTimeCompleted() {
                realSetting.markFirstTimeCompleted();
            }

            @Override
            public AppSettings getSettings() {
                return realSetting.getSettings();
            }

            @Override
            public void saveSettings(AppSettings settings) {
                realSetting.saveSettings(settings);
            }

            @Override
            public List<FolderBinding> getBoundFolders() {
                return realSetting.getBoundFolders();
            }
        };

        TagUpdate realTagUpdate = new TagUpdateImpl(tracingSqlite, tagDefRepo, basicInfoRepo);
        TagUpdate tracingTagUpdate = new TagUpdate() {
            @Override
            public void initDefaultTags() {
                recordedSteps.add("2:TagUpdate.initDefaultTags");
                realTagUpdate.initDefaultTags();
            }

            @Override
            public List<TagInfo> getAllTags() {
                return realTagUpdate.getAllTags();
            }

            @Override
            public boolean isValidNewTag(String tagName) {
                return realTagUpdate.isValidNewTag(tagName);
            }

            @Override
            public Optional<TagInfo> addGlobalTag(String tagName) {
                return realTagUpdate.addGlobalTag(tagName);
            }
        };

        Sort realSort = new SortImpl(basicInfoRepo, new com.hashloom.service.SortTool());
        Sort tracingSort = new Sort() {
            @Override
            public boolean isLibraryEmpty() {
                recordedSteps.add("5:Sort.isLibraryEmpty");
                return realSort.isLibraryEmpty();
            }

            @Override
            public List<ImageInfo> getSortedImages(SortMode sortMode) {
                return realSort.getSortedImages(sortMode);
            }

            @Override
            public List<ImageInfo> getSortedImagesByHashes(Collection<String> imageHashes, SortMode sortMode) {
                return realSort.getSortedImagesByHashes(imageHashes, sortMode);
            }

            @Override
            public List<ImageInfo> sortImages(List<ImageInfo> images, SortMode sortMode) {
                return realSort.sortImages(images, sortMode);
            }
        };

        AITaskScheduler noopScheduler = new AITaskScheduler() {
            @Override
            public void triggerAsync() {
            }

            @Override
            public boolean isRunning() {
                return false;
            }

            @Override
            public AIStatusState getStatusState() {
                return statusState;
            }
        };

        ImageImportImpl realImport = new ImageImportImpl(
                new com.hashloom.service.GetEXIF(),
                new com.hashloom.service.GetHash(new com.hashloom.service.HashTool()),
                basicInfoRepo,
                configManager);
        StartupServiceImpl realStartup = new StartupServiceImpl(
                basicInfoRepo, tagDefRepo, configManager, realImport, noopScheduler, statusState);
        StartupService tracingStartup = () -> {
            recordedSteps.add("4:StartupService.runStartupScanAsync");
            realStartup.runStartupScanAsync();
        };

        Constructor<ServiceContainer> ctor = ServiceContainer.class.getDeclaredConstructor(
                SQLiteConnection.class,
                ConfigManager.class,
                BasicInfoRepo.class,
                com.hashloom.repository.TagDefRepo.class,
                com.hashloom.repository.ImageTagRepo.class,
                com.hashloom.repository.EmbeddingRepo.class,
                AIStatusState.class,
                Setting.class,
                com.hashloom.service.ImageImport.class,
                Sort.class,
                com.hashloom.service.DisplayHelper.class,
                StartupService.class,
                TagUpdate.class,
                AITaskScheduler.class,
                com.hashloom.service.Search.class,
                com.hashloom.service.Modifier4IMG.class,
                com.hashloom.service.SigLIPInference.class);
        ctor.setAccessible(true);
        ServiceContainer customContainer = ctor.newInstance(
                tracingSqlite,
                configManager,
                basicInfoRepo,
                tagDefRepo,
                imageTagRepo,
                embeddingRepo,
                statusState,
                tracingSetting,
                realImport,
                tracingSort,
                new DisplayHelperImpl(),
                tracingStartup,
                tracingTagUpdate,
                noopScheduler,
                new SearchImpl(tagDefRepo, imageTagRepo, basicInfoRepo),
                new Modifier4IMGImpl(basicInfoRepo, tagDefRepo, imageTagRepo),
                null);

        AtomicReference<Main> mainRef = new AtomicReference<>();
        try {
            runOnFxAndWait(() -> {
                Stage stage = new Stage();
                Main mainApp = new Main();
                mainRef.set(mainApp);
                mainApp.startWithServices(stage, customContainer, false);
                return null;
            });

            assertEquals(
                    List.of(
                            "1:SQLiteConnection.initialize",
                            "2:TagUpdate.initDefaultTags",
                            "3:Setting.isFirstTime",
                            "4:StartupService.runStartupScanAsync",
                            "5:Sort.isLibraryEmpty"),
                    recordedSteps,
                    "Main 啟動順序必須嚴格遵守：SQLiteConnection 建表 -> TagUpdate.initDefaultTags() -> Setting.isFirstTime() -> StartupService [入口 A] -> Sort.isLibraryEmpty()");
            assertEquals(TagUpdateImpl.DEFAULT_TAG_NAMES.size(), tagDefRepo.findAll().size(), "預設標籤應於啟動階段寫入 TagDef");
        } finally {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (realStartup.isRunning() && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            runOnFxAndWait(() -> {
                if (mainRef.get() != null) {
                    mainRef.get().stop();
                }
                return null;
            });
        }
    }

    @Test
    void firstTimeStartup_withEmptyLibrary_seedsRealDefaultTags_loadsGuidanceThenOpensEmptyView() throws Exception {
        Path appData = tempDir.resolve("first-time-empty");
        AtomicInteger schedulerTriggers = new AtomicInteger(0);

        ServiceContainer container = createObservedRealTagContainer(appData, schedulerTriggers);
        AtomicReference<Main> mainRef = new AtomicReference<>();

        try {
            runOnFxAndWait(() -> {
                Stage stage = new Stage();
                Main mainApp = new Main();
                mainRef.set(mainApp);
                mainApp.startWithServices(stage, container, false);

                // 1. 啟動時已透過真實 TagUpdateImpl.initDefaultTags() 寫入預設標籤（IsDefault=1, TextVector=NULL），且主視窗預設最大化
                assertTrue(stage.isMaximized(), "主視窗啟動時應預設為全螢幕最大化");
                assertEquals(TagUpdateImpl.DEFAULT_TAG_NAMES.size(), container.getTagUpdateService().getAllTags().size());
                assertTrue(container.getTagDefRepo().hasTagsWithoutTextVector());
                assertEquals(Main.GUIDANCE_FXML, mainApp.getActiveMainViewFxml());
                GuidanceController guidance = mainApp.getActiveGuidanceController();
                assertNotNull(guidance);
                assertNull(mainApp.getActiveEmptyController());
                assertNull(mainApp.getActiveSortedController());
                assertTrue(container.getConfigManager().isFirstTime());

                // 首次啟動不觸發 StartupService
                StartupServiceImpl startup = (StartupServiceImpl) container.getStartupService();
                assertFalse(startup.isRunning());
                assertEquals(0, schedulerTriggers.get());

                // 2. 關閉 Guidance（點擊開始使用）-> 透過真實 SettingImpl 將 isFirstTime 更新為 0，再因空庫進入 Empty.fxml
                Button startButton = getField(guidance, "startButton", Button.class);
                startButton.fire();

                assertFalse(container.getConfigManager().isFirstTime(), "關閉 Guidance 後 config.json 之 isFirstTime 應更新為 0");
                assertFalse(container.getSettingService().isFirstTime());
                assertEquals(Main.EMPTY_FXML, mainApp.getActiveMainViewFxml());
                assertNotNull(mainApp.getActiveEmptyController());
                assertNull(mainApp.getActiveGuidanceController());
                return null;
            });
        } finally {
            runOnFxAndWait(() -> {
                if (mainRef.get() != null) {
                    mainRef.get().stop();
                }
                return null;
            });
        }
    }

    @Test
    void firstTimeStartup_withNonEmptyLibrary_loadsGuidanceThenRoutesToSortedViewAfterClose() throws Exception {
        Path appData = tempDir.resolve("first-time-non-empty");
        SQLiteConnection preConn = SQLiteConnection.inDirectory(appData);
        preConn.initialize();
        BasicInfoRepo preRepo = new BasicInfoRepo(preConn);
        Path imgPath = TestImageFixtures.writePng(tempDir.resolve("preexisting/one.png"), 300, 200, Color.CYAN);
        preRepo.insertIgnore(new ImageInfo(
                "hash-pre-001",
                null,
                null,
                imgPath.toString(),
                LocalDateTime.of(2026, 6, 1, 12, 0),
                200,
                300,
                ImageStatus.DONE));

        AtomicInteger schedulerTriggers = new AtomicInteger(0);
        ServiceContainer container = createObservedRealTagContainer(appData, schedulerTriggers);
        AtomicReference<Main> mainRef = new AtomicReference<>();

        try {
            runOnFxAndWait(() -> {
                Stage stage = new Stage();
                Main mainApp = new Main();
                mainRef.set(mainApp);
                mainApp.startWithServices(stage, container, false);

                assertEquals(Main.GUIDANCE_FXML, mainApp.getActiveMainViewFxml());
                assertNotNull(mainApp.getActiveGuidanceController());

                // 關閉 Guidance -> isFirstTime = 0，且 Sort.isLibraryEmpty() = false -> 進入 Sorted.fxml
                mainApp.getActiveGuidanceController().completeAndClose();

                assertFalse(container.getConfigManager().isFirstTime());
                assertEquals(Main.SORTED_FXML, mainApp.getActiveMainViewFxml());
                SortedController sorted = mainApp.getActiveSortedController();
                assertNotNull(sorted);
                Label imageCountLabel = getField(sorted, "imageCountLabel", Label.class);
                assertEquals("共 1 張圖片", imageCountLabel.getText());
                return null;
            });
        } finally {
            runOnFxAndWait(() -> {
                if (mainRef.get() != null) {
                    mainRef.get().stop();
                }
                return null;
            });
        }
    }

    @Test
    void nonFirstTimeStartup_withEmptyLibrary_loadsEmptyViewAndWiresRealSettingController() throws Exception {
        Path appData = tempDir.resolve("returning-empty");
        Path boundFolder = Files.createDirectories(tempDir.resolve("BoundEmptyGallery"));
        ConfigManager preConfig = ConfigManager.inDirectory(appData);
        preConfig.setFirstTime(false);
        preConfig.addBoundFolder(boundFolder.toString(), false);

        AtomicInteger schedulerTriggers = new AtomicInteger(0);
        ServiceContainer container = createObservedRealTagContainer(appData, schedulerTriggers);
        AtomicReference<Main> mainRef = new AtomicReference<>();

        try {
            runOnFxAndWait(() -> {
                Stage stage = new Stage();
                Main mainApp = new Main();
                mainRef.set(mainApp);
                mainApp.startWithServices(stage, container, false);

                // 非首次啟動 + 空圖庫 -> 立即載入 Empty.fxml，不阻塞前台
                assertTrue(stage.isMaximized(), "主視窗啟動時應預設為全螢幕最大化");
                assertEquals(TagUpdateImpl.DEFAULT_TAG_NAMES.size(), container.getTagUpdateService().getAllTags().size());
                assertEquals(Main.EMPTY_FXML, mainApp.getActiveMainViewFxml());
                assertNotNull(mainApp.getActiveEmptyController());
                return null;
            });

            StartupServiceImpl startup = (StartupServiceImpl) container.getStartupService();
            awaitFxCondition(() -> !startup.isRunning(), Duration.ofSeconds(5));
            assertEquals(0, schedulerTriggers.get(), "空圖庫無新增檔案時不觸發 AITaskScheduler");

            // 驗證 SettingController 已透過 ControllerFactory 接上真實 SettingImpl 並持久化至 config.json
            runOnFxAndWait(() -> {
                FXMLLoader settingLoader = mainRef.get().loadInitializedSettingView(() -> {});
                SettingController settingController = settingLoader.getController();
                Parent settingRoot = settingLoader.getRoot();

                CheckBox firstTimeCheckBox = getField(settingController, "firstTimeCheckBox", CheckBox.class);
                ListView<?> foldersView = getField(settingController, "boundFoldersListView", ListView.class);
                Button toggleScopeButton = getField(settingController, "toggleScopeButton", Button.class);
                Button saveButton = (Button) settingRoot.lookup("#saveButton");

                assertFalse(firstTimeCheckBox.isSelected());
                assertEquals(1, foldersView.getItems().size());
                FolderBinding initialBinding = assertInstanceOf(FolderBinding.class, foldersView.getItems().get(0));
                assertEquals(ScanScope.CURRENT_FOLDER_ONLY, initialBinding.getScanScope());

                // 於 SettingController 切換掃描範圍為含子資料夾並儲存 -> 驗證真實寫入磁碟 config.json
                foldersView.getSelectionModel().select(0);
                toggleScopeButton.fire();
                saveButton.fire();

                ConfigManager reloadedConfig = ConfigManager.inDirectory(appData);
                assertFalse(reloadedConfig.isFirstTime());
                assertEquals(1, reloadedConfig.getBoundFolders().size());
                assertEquals(ScanScope.INCLUDE_SUBFOLDERS, reloadedConfig.getBoundFolders().get(0).getScanScope());
                return null;
            });
        } finally {
            runOnFxAndWait(() -> {
                if (mainRef.get() != null) {
                    mainRef.get().stop();
                }
                return null;
            });
        }
    }

    @Test
    void nonFirstTimeStartup_withNonEmptyLibraryAndNewDiskFile_loadsSortedImmediatelyAndRunsIncrementalScan()
            throws Exception {
        Path appData = tempDir.resolve("returning-non-empty");
        Path boundFolder = Files.createDirectories(tempDir.resolve("ArtistFolder"));

        // 預先建立 1 張已匯入圖片（Status = done）與綁定紀錄（isFirstTime = 0）
        ServiceContainer seedContainer = ServiceContainer.createInDirectory(appData);
        try {
            TestImageFixtures.writePng(boundFolder.resolve("seed.png"), 250, 200, Color.GREEN);
            List<ImageInfo> seeded = seedContainer.getImageImportService().importFolder(boundFolder, true);
            assertEquals(1, seeded.size());
            assertTrue(seedContainer.getBasicInfoRepo().updateStatus(seeded.get(0).getImageHash(), ImageStatus.DONE));
            seedContainer.getSettingService().markFirstTimeCompleted();
        } finally {
            seedContainer.shutdown();
        }

        // 模擬關閉期間使用者在已綁定資料夾放入 1 張新圖片
        TestImageFixtures.writeJpeg(boundFolder.resolve("added_while_closed.jpg"), 320, 240, Color.ORANGE);
        byte[] configBytesBeforeRestart = Files.readAllBytes(ConfigManager.inDirectory(appData).getConfigFile());

        AtomicInteger schedulerTriggers = new AtomicInteger(0);
        ServiceContainer container = createObservedRealTagContainer(appData, schedulerTriggers);
        AtomicReference<Main> mainRef = new AtomicReference<>();

        try {
            runOnFxAndWait(() -> {
                Stage stage = new Stage();
                Main mainApp = new Main();
                mainRef.set(mainApp);
                mainApp.startWithServices(stage, container, false);

                // 前台立即載入 Sorted.fxml，不因背景掃描而阻塞
                assertEquals(Main.SORTED_FXML, mainApp.getActiveMainViewFxml());
                assertNotNull(mainApp.getActiveSortedController());
                return null;
            });

            StartupServiceImpl startup = (StartupServiceImpl) container.getStartupService();
            awaitFxCondition(
                    () -> !startup.isRunning()
                            && container.getBasicInfoRepo().count() == 2L
                            && schedulerTriggers.get() == 1
                            && container.getAiStatusState().isIncrementalScanNoticeVisible(),
                    Duration.ofSeconds(5));
            flushFxQueue();

            runOnFxAndWait(() -> {
                SortedController sorted = mainRef.get().getActiveSortedController();
                Label noticeLabel = getField(sorted, "incrementalNoticeLabel", Label.class);
                assertTrue(noticeLabel.isVisible(), "Sorted 畫面應顯示背景增量掃描提示");
                assertEquals(AIStatusState.DEFAULT_INCREMENTAL_SCAN_MESSAGE, noticeLabel.getText());
                return null;
            });

            assertEquals(1L, container.getBasicInfoRepo().countByStatus(ImageStatus.DONE));
            assertEquals(1L, container.getBasicInfoRepo().countByStatus(ImageStatus.NOT_YET));
            assertEquals(
                    List.copyOf(BytesList.of(configBytesBeforeRestart)),
                    List.copyOf(BytesList.of(Files.readAllBytes(container.getConfigManager().getConfigFile()))),
                    "背景增量掃描不得修改 config.json");
        } finally {
            runOnFxAndWait(() -> {
                if (mainRef.get() != null) {
                    mainRef.get().stop();
                }
                return null;
            });
        }
    }

    private static ServiceContainer createObservedRealTagContainer(Path appData, AtomicInteger schedulerTriggers) {
        AIStatusState probeState = new AIStatusState();
        AITaskScheduler spyScheduler = new AITaskScheduler() {
            @Override
            public void triggerAsync() {
                schedulerTriggers.incrementAndGet();
            }

            @Override
            public boolean isRunning() {
                return false;
            }

            @Override
            public AIStatusState getStatusState() {
                return probeState;
            }
        };
        return ServiceContainer.createInDirectory(appData, spyScheduler, null);
    }

    private static final class BytesList {
        private static List<Byte> of(byte[] bytes) {
            Byte[] boxed = new Byte[bytes.length];
            for (int i = 0; i < bytes.length; i++) {
                boxed[i] = bytes[i];
            }
            return List.of(boxed);
        }
    }

    private static <T> T getField(Object target, String fieldName, Class<T> fieldType) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return fieldType.cast(field.get(target));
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
        assertTrue(latch.await(10, TimeUnit.SECONDS), "FX 執行緒等待逾時");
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

    private static void awaitFxCondition(Callable<Boolean> condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(runOnFxAndWait(condition))) {
                return;
            }
            Thread.sleep(15L);
        }
        assertTrue(Boolean.TRUE.equals(runOnFxAndWait(condition)), "等待 FX 狀態條件逾時");
    }
}
