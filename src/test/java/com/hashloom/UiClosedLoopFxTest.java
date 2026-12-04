package com.hashloom;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ScanScope;
import com.hashloom.model.SortMode;
import com.hashloom.model.SystemStatus;
import com.hashloom.service.DisplayHelper;
import com.hashloom.service.GetTagBoolean;
import com.hashloom.service.HardwareDetector;
import com.hashloom.service.ImageImport;
import com.hashloom.service.Modifier4IMG;
import com.hashloom.service.Search;
import com.hashloom.service.Setting;
import com.hashloom.service.SigLIPInference;
import com.hashloom.service.SigLIPTestFixtures;
import com.hashloom.service.Sort;
import com.hashloom.service.StartupService;
import com.hashloom.service.TagUpdate;
import com.hashloom.service.TestImageFixtures;
import com.hashloom.service.impl.StartupServiceImpl;
import com.hashloom.state.AIStatusState;
import com.hashloom.ui.controller.AddTagController;
import com.hashloom.ui.controller.CPUController;
import com.hashloom.ui.controller.ChosenNoneController;
import com.hashloom.ui.controller.EmptyController;
import com.hashloom.ui.controller.GuidanceController;
import com.hashloom.ui.controller.Modifier4IMGController;
import com.hashloom.ui.controller.SearchController;
import com.hashloom.ui.controller.SettingController;
import com.hashloom.ui.controller.SortedController;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.image.ImageView;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全真實組件 JavaFX 畫面載入、事件掛鉤與跨執行緒 AIStatusState 狀態同步閉環測試（零 Mock Stub）。
 * 在 JavaFX Application Thread 實際載入全部 9 份 FXML 與 Controller 並串接真實 SQLite + ONNX 服務驗證互動流程。
 */
class UiClosedLoopFxTest {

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
    void allNineFxmlViewsLoadAndWireControllersCleanly() throws Exception {
        runOnFxAndWait(() -> {
            assertNotNull(loadFxml("/com/hashloom/fxml/Guidance.fxml").<GuidanceController>getController());
            assertNotNull(loadFxml("/com/hashloom/fxml/Empty.fxml").<EmptyController>getController());
            assertNotNull(loadFxml("/com/hashloom/fxml/Setting.fxml").<SettingController>getController());
            assertNotNull(loadFxml("/com/hashloom/fxml/Sorted.fxml").<SortedController>getController());
            assertNotNull(loadFxml("/com/hashloom/fxml/AddTag.fxml").<AddTagController>getController());
            assertNotNull(loadFxml("/com/hashloom/fxml/Search.fxml").<SearchController>getController());
            assertNotNull(loadFxml("/com/hashloom/fxml/Modifier4IMG.fxml").<Modifier4IMGController>getController());
            assertNotNull(loadFxml("/com/hashloom/fxml/ChosenNone.fxml").<ChosenNoneController>getController());
            assertNotNull(loadFxml("/com/hashloom/fxml/CPU.fxml").<CPUController>getController());
            return null;
        });
    }

    @Test
    void addTagEmptyAndValidFlow_syncsSortedLoadingAndStayAndCpuWarningOnce() throws Exception {
        ServiceContainer container = createRealContainer(tempDir.resolve("flow1"), true);
        container.getTagUpdateService().initDefaultTags();

        Path emptyFolder = Files.createDirectories(tempDir.resolve("EmptyDir"));
        Path artworkFolder = Files.createDirectories(tempDir.resolve("Artwork"));
        for (int i = 1; i <= 6; i++) {
            TestImageFixtures.writePng(
                    artworkFolder.resolve("art_" + i + ".png"),
                    240,
                    180,
                    new Color(20 * i, 90, 170));
        }

        AIStatusState statusState = container.getAiStatusState();
        Setting setting = container.getSettingService();
        Sort sort = container.getSortService();
        DisplayHelper displayHelper = container.getDisplayHelper();
        ImageImport imageImport = container.getImageImportService();
        TagUpdate tagUpdate = container.getTagUpdateService();
        var scheduler = container.getAiTaskScheduler();

        AtomicBoolean guidanceNavigated = new AtomicBoolean(false);
        AtomicInteger chosenNoneCount = new AtomicInteger(0);
        AtomicBoolean addTagClosed = new AtomicBoolean(false);
        AtomicBoolean completedEmptyFlag = new AtomicBoolean(true);
        AtomicInteger cpuWarningPopupCount = new AtomicInteger(0);
        AtomicInteger sortGetCallsDuringLoading = new AtomicInteger(0);

        Sort observingSort = new Sort() {
            @Override
            public boolean isLibraryEmpty() {
                return sort.isLibraryEmpty();
            }

            @Override
            public List<ImageInfo> getSortedImages(SortMode sortMode) {
                if (statusState.getStatus() == SystemStatus.LOADING) {
                    sortGetCallsDuringLoading.incrementAndGet();
                }
                return sort.getSortedImages(sortMode);
            }

            @Override
            public List<ImageInfo> getSortedImagesByHashes(Collection<String> imageHashes, SortMode sortMode) {
                return sort.getSortedImagesByHashes(imageHashes, sortMode);
            }

            @Override
            public List<ImageInfo> sortImages(List<ImageInfo> images, SortMode sortMode) {
                return sort.sortImages(images, sortMode);
            }
        };

        AtomicReference<SortedController> sortedRef = new AtomicReference<>();
        AtomicReference<AddTagController> addTagRef = new AtomicReference<>();

        try {
            runOnFxAndWait(() -> {
                // 1. Guidance 完成後 isFirstTime = false
                FXMLLoader guidanceLoader = loadFxml("/com/hashloom/fxml/Guidance.fxml");
                GuidanceController guidanceController = guidanceLoader.getController();
                guidanceController.initializeContext(setting, () -> guidanceNavigated.set(true));
                guidanceController.completeAndClose();
                assertTrue(guidanceNavigated.get());
                assertFalse(setting.isFirstTime());

                // 2. AddTag part1：空資料夾觸發 ChosenNone，且停留於 part1
                FXMLLoader addTagLoader = loadFxml("/com/hashloom/fxml/AddTag.fxml");
                AddTagController addTagController = addTagLoader.getController();
                addTagRef.set(addTagController);

                addTagController.initializeContext(
                        imageImport,
                        tagUpdate,
                        scheduler,
                        folder -> chosenNoneCount.incrementAndGet(),
                        () -> addTagClosed.set(true),
                        () -> {},
                        () -> {
                            completedEmptyFlag.set(observingSort.isLibraryEmpty());
                            try {
                                URL sortedUrl = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/Sorted.fxml"));
                                FXMLLoader sortedLoader = new FXMLLoader(sortedUrl);
                                sortedLoader.setControllerFactory(type -> new SortedController(
                                        observingSort,
                                        displayHelper,
                                        statusState,
                                        () -> {},
                                        () -> {},
                                        () -> {},
                                        () -> {},
                                        img -> {},
                                        cpuWarningPopupCount::incrementAndGet));
                                sortedLoader.load();
                                sortedRef.set(sortedLoader.getController());
                            } catch (IOException ex) {
                                throw new IllegalStateException(ex);
                            }
                        });

                TextField folderPathField = getField(addTagController, "folderPathField", TextField.class);
                Button part1Confirm = getField(addTagController, "part1ConfirmButton", Button.class);
                VBox part1Pane = getField(addTagController, "part1Pane", VBox.class);
                VBox part2Pane = getField(addTagController, "part2Pane", VBox.class);

                folderPathField.setText(emptyFolder.toString());
                part1Confirm.fire();
                assertEquals(1, chosenNoneCount.get());
                assertTrue(part1Pane.isVisible(), "空資料夾關閉 ChosenNone 後必須留於 AddTag part1");
                assertFalse(part2Pane.isVisible());

                // 3. AddTag part1 重選有效資料夾 -> 非阻塞 javafx.concurrent.Task 執行 importFolder 後自動切入 part2
                folderPathField.setText(artworkFolder.toString());
                part1Confirm.fire();
                return null;
            });

            awaitFxCondition(() -> {
                AddTagController addTagController = addTagRef.get();
                VBox part2Pane = getField(addTagController, "part2Pane", VBox.class);
                return part2Pane.isVisible() && !addTagController.isImportingInProgress();
            }, Duration.ofSeconds(5));

            runOnFxAndWait(() -> {
                AddTagController addTagController = addTagRef.get();
                VBox part1Pane = getField(addTagController, "part1Pane", VBox.class);
                VBox part2Pane = getField(addTagController, "part2Pane", VBox.class);
                assertFalse(part1Pane.isVisible());
                assertTrue(part2Pane.isVisible());

                TextField newTagField = getField(addTagController, "newTagField", TextField.class);
                Button part2Confirm = getField(addTagController, "part2ConfirmButton", Button.class);
                newTagField.setText("線稿");
                part2Confirm.fire();

                assertTrue(addTagClosed.get());
                assertFalse(completedEmptyFlag.get());
                return null;
            });

            // 等待背景算圖結束並回到 STAY，再確保 JavaFX 佇列事件全部消化完畢
            awaitFxCondition(
                    () -> !scheduler.isRunning()
                            && statusState.getStatus() == SystemStatus.STAY
                            && container.getBasicInfoRepo().countByStatus(ImageStatus.DONE) == 6L,
                    Duration.ofSeconds(10));
            flushFxQueue();

            runOnFxAndWait(() -> {
                SortedController sortedController = sortedRef.get();
                Label systemStatusLabel = getField(sortedController, "systemStatusLabel", Label.class);
                HBox progressRow = getField(sortedController, "progressRow", HBox.class);
                ProgressBar aiProgressBar = getField(sortedController, "aiProgressBar", ProgressBar.class);
                Label imageCountLabel = getField(sortedController, "imageCountLabel", Label.class);

                assertEquals(0, sortGetCallsDuringLoading.get(), "loading 期間不可觸發主畫面網格重繪");
                assertEquals("狀態：stay", systemStatusLabel.getText());
                assertFalse(progressRow.isVisible(), "回到 stay 後應隱藏進度條");
                assertEquals(0.0, aiProgressBar.getProgress(), 0.001);
                assertEquals("共 6 張圖片", imageCountLabel.getText());
                assertEquals(1, cpuWarningPopupCount.get(), "CPU 降級警告應透過 SortedController 觸發一次");

                // 同一啟動階段再次新增全域標籤 -> 不再觸發第二次 CPU 警告
                assertTrue(tagUpdate.addGlobalTag("概念圖").isPresent());
                scheduler.triggerAsync();
                return null;
            });

            awaitFxCondition(
                    () -> !scheduler.isRunning()
                            && statusState.getStatus() == SystemStatus.STAY
                            && container.getBasicInfoRepo().countByStatus(ImageStatus.DONE) == 6L,
                    Duration.ofSeconds(10));
            flushFxQueue();

            runOnFxAndWait(() -> {
                assertEquals(1, cpuWarningPopupCount.get(), "同一次啟動期間 CPU 警告不可重複觸發");
                sortedRef.get().dispose();
                return null;
            });
        } finally {
            container.shutdown();
        }
    }

    @Test
    void searchAndModifier4ImgControllers_loadRealImages_preserveManualEdits_andKeepPlaceholderButtonsInert()
            throws Exception {
        ServiceContainer container = createRealContainer(tempDir.resolve("flow2"), false);
        container.getTagUpdateService().initDefaultTags();

        Path sampleFolder = Files.createDirectories(tempDir.resolve("SampleGallery"));
        Path img1Path = TestImageFixtures.writePng(sampleFolder.resolve("beach_01.png"), 320, 200, Color.CYAN);
        TestImageFixtures.writeJpeg(sampleFolder.resolve("city_02.jpg"), 320, 200, Color.MAGENTA);

        List<ImageInfo> imported = container.getImageImportService().importFolder(
                sampleFolder.toString(), ScanScope.CURRENT_FOLDER_ONLY);
        assertEquals(2, imported.size());
        String targetHash = imported.stream()
                .filter(img -> img.getFilePath().endsWith("beach_01.png"))
                .findFirst()
                .orElseThrow()
                .getImageHash();

        container.getAiTaskScheduler().triggerAsync();
        awaitFxCondition(
                () -> !container.getAiTaskScheduler().isRunning()
                        && container.getBasicInfoRepo().countByStatus(ImageStatus.DONE) == 2L,
                Duration.ofSeconds(10));

        Search search = container.getSearchService();
        Modifier4IMG modifier = container.getModifier4IMGService();
        Sort sort = container.getSortService();
        DisplayHelper displayHelper = container.getDisplayHelper();
        Setting setting = container.getSettingService();
        AIStatusState statusState = container.getAiStatusState();

        AtomicReference<Modifier4IMGController> modRef = new AtomicReference<>();

        try {
            runOnFxAndWait(() -> {
                FXMLLoader sortedLoader = loadFxml("/com/hashloom/fxml/Sorted.fxml");
                SortedController sortedController = sortedLoader.getController();
                sortedController.initializeContext(
                        sort, displayHelper, statusState,
                        () -> {}, () -> {}, () -> {}, img -> {}, () -> {});

                // 1. SearchController 執行篩選並回傳至 SortedController
                FXMLLoader searchLoader = loadFxml("/com/hashloom/fxml/Search.fxml");
                SearchController searchController = searchLoader.getController();
                searchController.initializeContext(
                        search,
                        sortedController::applySearchResults,
                        sortedController::clearSearchFilter,
                        () -> {});

                Button applySearchButton = getField(searchController, "applySearchButton", Button.class);
                applySearchButton.fire();
                assertTrue(sortedController.isSearchFilterActive());

                Button clearFilterButton = getField(searchController, "clearFilterButton", Button.class);
                clearFilterButton.fire();
                assertFalse(sortedController.isSearchFilterActive());

                // 2. Modifier4IMGController 載入真實單圖並驗證保留之無操作 UI 按鈕可安全點擊
                FXMLLoader modLoader = loadFxml("/com/hashloom/fxml/Modifier4IMG.fxml");
                Modifier4IMGController modController = modLoader.getController();
                modRef.set(modController);
                modController.initializeContext(modifier, targetHash, () -> {}, () -> {});

                Button copyImageButton = getField(modController, "copyImageButton", Button.class);
                Button openFileLocationButton = getField(modController, "openFileLocationButton", Button.class);
                assertNotNull(copyImageButton);
                assertNotNull(openFileLocationButton);
                copyImageButton.fire();
                openFileLocationButton.fire();

                // 切換「星空」標籤狀態並儲存 -> 標記為手動編輯（IsManual = 1）
                FlowPane allTagsFlowPane = getField(modController, "allTagsFlowPane", FlowPane.class);
                ToggleButton nightToggle = allTagsFlowPane.getChildren().stream()
                        .filter(ToggleButton.class::isInstance)
                        .map(ToggleButton.class::cast)
                        .filter(btn -> btn.getText().startsWith("星空"))
                        .findFirst()
                        .orElseThrow();
                boolean expectedMatchAfterClick = !nightToggle.isSelected();
                nightToggle.fire();
                Button saveButton = getField(modController, "saveButton", Button.class);
                assertFalse(saveButton.isDisable());
                saveButton.fire();

                assertTrue(modifier.getTagsForImage(targetHash).stream()
                        .anyMatch(t -> "星空".equals(t.getTagName())
                                && t.isMatch() == expectedMatchAfterClick
                                && t.isManual()));

                // 3. SettingController 檢視並儲存設定
                FXMLLoader settingLoader = loadFxml("/com/hashloom/fxml/Setting.fxml");
                SettingController settingController = settingLoader.getController();
                settingController.initializeContext(setting, () -> {});
                ListView<?> foldersView = getField(settingController, "boundFoldersListView", ListView.class);
                assertEquals(1, foldersView.getItems().size());
                foldersView.getSelectionModel().select(0);
                getField(settingController, "toggleScopeButton", Button.class).fire();
                CheckBox firstTimeCheckBox = getField(settingController, "firstTimeCheckBox", CheckBox.class);
                firstTimeCheckBox.setSelected(false);
                Button settingSaveButton = (Button) settingLoader.<Parent>getRoot().lookup("#saveButton");
                assertNotNull(settingSaveButton);
                settingSaveButton.fire();
                assertFalse(setting.isFirstTime());

                sortedController.dispose();
                return null;
            });

            // 驗證 Modifier4IMGController 非同步載入了磁碟真實圖片預覽，且原始檔案存在未損壞
            assertTrue(Files.exists(img1Path));
            awaitFxCondition(() -> {
                ImageView previewImageView = getField(modRef.get(), "previewImageView", ImageView.class);
                return previewImageView.isVisible() && previewImageView.getImage() != null;
            }, Duration.ofSeconds(5));
        } finally {
            container.shutdown();
        }
    }

    @Test
    void v2_standaloneGlobalTagEntry_andEarlyCpuWarningCaughtInSortedInitialize() throws Exception {
        ServiceContainer container = createRealContainer(tempDir.resolve("flow3"), false);
        container.getTagUpdateService().initDefaultTags();

        Path folder = Files.createDirectories(tempDir.resolve("SeedGallery"));
        for (int i = 1; i <= 4; i++) {
            TestImageFixtures.writePng(folder.resolve("seed_" + i + ".png"), 180, 180, new Color(40 * i, 120, 90));
        }
        container.getImageImportService().importFolder(folder.toString(), ScanScope.CURRENT_FOLDER_ONLY);
        container.getAiTaskScheduler().triggerAsync();
        awaitFxCondition(
                () -> !container.getAiTaskScheduler().isRunning()
                        && container.getBasicInfoRepo().countByStatus(ImageStatus.DONE) == 4L,
                Duration.ofSeconds(10));

        AIStatusState statusState = container.getAiStatusState();
        Sort sort = container.getSortService();
        DisplayHelper displayHelper = container.getDisplayHelper();
        ImageImport imageImport = container.getImageImportService();
        TagUpdate tagUpdate = container.getTagUpdateService();
        var scheduler = container.getAiTaskScheduler();

        AtomicInteger cpuPopupCount = new AtomicInteger(0);
        AtomicInteger manageTagsHookCount = new AtomicInteger(0);
        AtomicReference<SortedController> sortedRef = new AtomicReference<>();

        try {
            // 模擬背景執行緒早於 SortedController 載入前即設下 warningCpuPending = true
            assertTrue(statusState.requestCpuWarningOnce());
            flushFxQueue();

            runOnFxAndWait(() -> {
                assertTrue(statusState.isWarningCpuPending());

                // 透過 ControllerFactory 注入真實服務，驗證 SortedController.initialize() 主動檢查並捕獲 warningCpuPending
                URL sortedUrl = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/Sorted.fxml"));
                FXMLLoader sortedLoader = new FXMLLoader(sortedUrl);
                sortedLoader.setControllerFactory(type -> new SortedController(
                        sort,
                        displayHelper,
                        statusState,
                        () -> {},
                        manageTagsHookCount::incrementAndGet,
                        () -> {},
                        () -> {},
                        img -> {},
                        cpuPopupCount::incrementAndGet));
                sortedLoader.load();
                SortedController sortedController = sortedLoader.getController();
                sortedRef.set(sortedController);

                assertEquals(1, cpuPopupCount.get(), "SortedController.initialize() 應主動檢查並捕獲 warningCpuPending");
                assertFalse(statusState.isWarningCpuPending(), "觸發後應立即重置 warningCpuPending = false");

                Button manageTagsButton = getField(sortedController, "manageTagsButton", Button.class);
                manageTagsButton.fire();
                assertEquals(1, manageTagsHookCount.get(), "Sorted 側邊欄獨立管理標籤按鈕應正確觸發掛鉤");

                // 驗證 AddTag(part1) 之「略過資料夾選擇，直接管理標籤」與直接進入 part2 模式
                FXMLLoader addTagLoader = loadFxml("/com/hashloom/fxml/AddTag.fxml");
                AddTagController addTagController = addTagLoader.getController();
                addTagController.initializeContext(
                        imageImport, tagUpdate, scheduler, dir -> {}, () -> {}, () -> {}, () -> {}, false);

                Button skipToPart2Button = getField(addTagController, "skipToPart2Button", Button.class);
                VBox part1Pane = getField(addTagController, "part1Pane", VBox.class);
                VBox part2Pane = getField(addTagController, "part2Pane", VBox.class);
                skipToPart2Button.fire();
                assertFalse(part1Pane.isVisible());
                assertTrue(part2Pane.isVisible(), "點擊略過資料夾選擇後應直接進入 AddTag(part2)");

                TextField newTagField = getField(addTagController, "newTagField", TextField.class);
                Button part2Confirm = getField(addTagController, "part2ConfirmButton", Button.class);
                newTagField.setText("平塗");
                part2Confirm.fire();
                return null;
            });

            awaitFxCondition(
                    () -> !scheduler.isRunning()
                            && statusState.getStatus() == SystemStatus.STAY
                            && container.getBasicInfoRepo().countByStatus(ImageStatus.DONE) == 4L,
                    Duration.ofSeconds(10));
            flushFxQueue();

            runOnFxAndWait(() -> {
                assertTrue(tagUpdate.getAllTags().stream().anyMatch(t -> "平塗".equals(t.getTagName())));
                assertEquals(4L, container.getBasicInfoRepo().countByStatus(ImageStatus.DONE));
                sortedRef.get().dispose();
                return null;
            });
        } finally {
            container.shutdown();
        }
    }

    @Test
    void startupIncrementalScan_updatesSortedBannerAndRefreshesToAllDoneImagesOnStay() throws Exception {
        Path appData = tempDir.resolve("flow4-appdata");
        Path boundFolderA = Files.createDirectories(tempDir.resolve("BoundFolderA"));
        Path unmountedFolderB = tempDir.resolve("UnmountedExternalDrive/GalleryB");

        // 第一輪：先綁定資料夾並寫入 6 張既有圖片
        ServiceContainer setupContainer = createRealContainer(appData, false);
        try {
            setupContainer.getTagUpdateService().initDefaultTags();
            for (int i = 1; i <= 6; i++) {
                TestImageFixtures.writePng(
                        boundFolderA.resolve("existing_" + i + ".png"),
                        160,
                        120,
                        new Color(25 * i, 160, 80));
            }
            setupContainer.getImageImportService().importFolder(boundFolderA.toString(), ScanScope.CURRENT_FOLDER_ONLY);
            setupContainer.getConfigManager().addBoundFolder(unmountedFolderB.toString(), true);
            setupContainer.getSettingService().markFirstTimeCompleted();
            setupContainer.getAiTaskScheduler().triggerAsync();
            awaitFxCondition(
                    () -> !setupContainer.getAiTaskScheduler().isRunning()
                            && setupContainer.getBasicInfoRepo().countByStatus(ImageStatus.DONE) == 6L,
                    Duration.ofSeconds(10));
        } finally {
            setupContainer.shutdown();
        }

        // 模擬關閉期間於資料夾 A 放入 10 張新圖片
        for (int i = 1; i <= 10; i++) {
            TestImageFixtures.writeJpeg(
                    boundFolderA.resolve("incremental_" + i + ".jpg"),
                    200,
                    150,
                    new Color(10 * i, 150, 80));
        }

        ServiceContainer runtimeContainer = createRealContainer(appData, false);
        AIStatusState statusState = runtimeContainer.getAiStatusState();
        Sort sort = runtimeContainer.getSortService();
        DisplayHelper displayHelper = runtimeContainer.getDisplayHelper();
        StartupService startupService = runtimeContainer.getStartupService();
        StartupServiceImpl startupImpl = (StartupServiceImpl) startupService;

        AtomicReference<SortedController> sortedRef = new AtomicReference<>();
        AtomicBoolean sawIncrementalBannerTextOnFx = new AtomicBoolean(false);

        try {
            runOnFxAndWait(() -> {
                URL sortedUrl = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/Sorted.fxml"));
                FXMLLoader sortedLoader = new FXMLLoader(sortedUrl);
                sortedLoader.setControllerFactory(type -> new SortedController(
                        sort, displayHelper, statusState,
                        () -> {}, () -> {}, () -> {}, () -> {}, img -> {}, () -> {}));
                sortedLoader.load();
                SortedController sortedController = sortedLoader.getController();
                sortedRef.set(sortedController);

                Label noticeLabel = getField(sortedController, "incrementalNoticeLabel", Label.class);
                noticeLabel.visibleProperty().addListener((obs, oldVal, newVal) -> {
                    if (Boolean.TRUE.equals(newVal)
                            && AIStatusState.DEFAULT_INCREMENTAL_SCAN_MESSAGE.equals(noticeLabel.getText())) {
                        sawIncrementalBannerTextOnFx.set(true);
                    }
                });

                startupService.runStartupScanAsync();
                return null;
            });

            awaitFxCondition(
                    () -> !startupImpl.isRunning()
                            && !runtimeContainer.getAiTaskScheduler().isRunning()
                            && statusState.getStatus() == SystemStatus.STAY
                            && runtimeContainer.getBasicInfoRepo().countByStatus(ImageStatus.DONE) == 16L,
                    Duration.ofSeconds(12));
            flushFxQueue();

            runOnFxAndWait(() -> {
                SortedController sortedController = sortedRef.get();
                Label noticeLabel = getField(sortedController, "incrementalNoticeLabel", Label.class);
                HBox progressRow = getField(sortedController, "progressRow", HBox.class);
                Label imageCountLabel = getField(sortedController, "imageCountLabel", Label.class);
                Label systemStatusLabel = getField(sortedController, "systemStatusLabel", Label.class);

                assertTrue(sawIncrementalBannerTextOnFx.get(), "Sorted 畫面應顯示「偵測到新增圖片，正在背景計算」提示");
                assertFalse(noticeLabel.isVisible(), "回到 stay 後增量提示應自動隱藏");
                assertFalse(progressRow.isVisible(), "回到 stay 後進度條應自動隱藏");
                assertEquals("共 16 張圖片", imageCountLabel.getText());
                assertEquals("狀態：stay", systemStatusLabel.getText());
                assertEquals(2, runtimeContainer.getConfigManager().getBoundFolders().size(), "未掛載資料夾綁定紀錄不可被刪除");

                sortedController.dispose();
                return null;
            });
        } finally {
            runtimeContainer.shutdown();
        }
    }

    private ServiceContainer createRealContainer(Path baseDir, boolean cpuFallback) throws IOException {
        Path appData = baseDir.resolve("appdata");
        Path modelDir = baseDir.resolve("models");
        Path visionPath = SigLIPTestFixtures.writeVisionOnnxModel(
                modelDir.resolve("vision_model.onnx"), 32, 8, "image_embeds", false);
        Path textPath = SigLIPTestFixtures.writeTextOnnxModel(
                modelDir.resolve("text_model.onnx"), 64, 8, "text_embeds", true);
        Path tokenizerPath = SigLIPTestFixtures.writeHuggingFaceTokenizerJson(modelDir.resolve("tokenizer.json"));

        HardwareDetector detector = new HardwareDetector(-1) {
            @Override
            public DetectionResult detect() {
                return cpuFallback ? DetectionResult.cpu() : DetectionResult.gpu();
            }
        };
        SigLIPInference sigLip = new SigLIPInference(visionPath, textPath, tokenizerPath);
        return ServiceContainer.createInDirectory(appData, detector, sigLip, new GetTagBoolean());
    }

    private static FXMLLoader loadFxml(String path) throws Exception {
        URL url = Objects.requireNonNull(UiClosedLoopFxTest.class.getResource(path), "Missing FXML: " + path);
        FXMLLoader loader = new FXMLLoader(url);
        Parent root = loader.load();
        assertNotNull(root);
        return loader;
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
