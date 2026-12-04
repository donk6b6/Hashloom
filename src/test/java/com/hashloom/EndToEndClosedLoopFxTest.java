package com.hashloom;

import ai.onnxruntime.OrtException;
import com.hashloom.model.DisplayTile;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ImageTagInfo;
import com.hashloom.model.ScanScope;
import com.hashloom.model.SearchCondition;
import com.hashloom.model.SearchQuery;
import com.hashloom.model.SortMode;
import com.hashloom.model.SystemStatus;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.ImageTagMatch;
import com.hashloom.service.GetTagBoolean;
import com.hashloom.service.HardwareDetector;
import com.hashloom.service.SigLIPInference;
import com.hashloom.service.SigLIPTestFixtures;
import com.hashloom.service.TestImageFixtures;
import com.hashloom.service.impl.AITaskSchedulerImpl;
import com.hashloom.service.impl.StartupServiceImpl;
import com.hashloom.service.impl.TagUpdateImpl;
import com.hashloom.state.AIStatusState;
import com.hashloom.ui.controller.AddTagController;
import com.hashloom.ui.controller.Modifier4IMGController;
import com.hashloom.ui.controller.SearchController;
import com.hashloom.ui.controller.SortedController;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.RadioButton;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 階段 4-3 全系統端對端真實閉環驗收測試（取代舊版 MockFlowIntegrationTest，嚴格對齊 AC-B1～AC-B7 與 architecture.md）。
 *
 * <p>透過真實 {@link Main}、{@link ServiceContainer}、全部 9 個 Controller、真實 SQLite（WAL）與真實 ONNX Runtime +
 * DJL HuggingFaceTokenizer 完整驗證：
 * <ul>
 *   <li>AC-B1：首次啟動 Guidance -> Empty -> AddTag(part1) ChosenNone / 非阻塞 Task 匯入 -> AddTag(part2) -> [入口 B] -> Sorted</li>
 *   <li>AC-B2：邊算邊用（loading 期間不重繪主網格、Search 即時篩選已 done 圖片、回到 stay 後自動單次刷新）</li>
 *   <li>AC-B3：多條件 AND/OR 搜尋、Modifier4IMG 手動修改不改動原圖內容與修改時間、新增全域標籤 need update 快取補算保留 IsManual=1</li>
 *   <li>AC-B4：重啟軟體非首次啟動 [入口 A] StartupService 自動增量掃描、提示橫幅、斷點續算與主網格刷新</li>
 *   <li>AC-B5：CPU 降級（micro-batch = 4）與單次啟動 WarningCPU 防呆</li>
 *   <li>AC-B6 / AC-B7：真實 SQLite 1,000 張條件篩選 &lt; 1 秒、600 張等寬排序與排版 &lt; 2 秒</li>
 * </ul>
 */
class EndToEndClosedLoopFxTest {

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
    void acB1_acB3_acB4_acB5_fullLifecycleThroughMain_firstLaunchImportEditTagAddAndRestartIncrementalScan()
            throws Exception {
        Path appData = tempDir.resolve("user-appdata");
        Path modelDir = createTestModelDir(tempDir.resolve("models"));

        Path emptyFolder = Files.createDirectories(tempDir.resolve("EmptyAlbum"));
        Path galleryFolder = Files.createDirectories(tempDir.resolve("Illustrations"));
        Path subFolder = Files.createDirectories(galleryFolder.resolve("Sketches"));

        Path img1 = TestImageFixtures.writePng(galleryFolder.resolve("girl_beach.png"), 240, 180, new Color(240, 60, 60));
        Path img2 = TestImageFixtures.writeJpeg(galleryFolder.resolve("scenery.jpg"), 300, 200, new Color(50, 200, 90));
        Path img3 = TestImageFixtures.writeDecodableWebp(subFolder.resolve("sketch.webp"), 200, 200, new Color(60, 90, 230));
        Path img4 = TestImageFixtures.writeJpeg(subFolder.resolve("night.jfif"), 260, 180, new Color(220, 190, 50));

        // 刻意固定 img1 修改時間並記錄原始位元組，驗證 AC-B3 非破壞性原則
        FileTime fixedLastModified = FileTime.fromMillis(1_715_000_000_000L);
        Files.setLastModifiedTime(img1, fixedLastModified);
        byte[] originalImg1Bytes = Files.readAllBytes(img1);

        // ==================== 第一階段（AC-B1 & AC-B5）：首次啟動 -> Guidance -> Empty -> AddTag 匯入 -> CPU 降級排程 ====================
        ServiceContainer firstSessionContainer = createRealContainerWithModels(appData, modelDir, true, 0L);
        AITaskSchedulerImpl firstScheduler = (AITaskSchedulerImpl) firstSessionContainer.getAiTaskScheduler();
        AtomicReference<Main> firstMainRef = new AtomicReference<>();

        try {
            runOnFxAndWait(() -> {
                Main app = new Main();
                firstMainRef.set(app);
                app.startWithServices(new Stage(), firstSessionContainer, false);

                // 首次啟動顯示 Guidance.fxml，且內建預設標籤已寫入 SQLite
                assertEquals(Main.GUIDANCE_FXML, app.getActiveMainViewFxml());
                assertEquals(TagUpdateImpl.DEFAULT_TAG_NAMES.size(), firstSessionContainer.getTagUpdateService().getAllTags().size());

                // 關閉 Guidance -> isFirstTime = 0 -> 圖庫為空進入 Empty.fxml
                app.getActiveGuidanceController().completeAndClose();
                assertFalse(firstSessionContainer.getSettingService().isFirstTime());
                assertEquals(Main.EMPTY_FXML, app.getActiveMainViewFxml());
                return null;
            });

            // 模擬開啟 AddTag 精靈：空資料夾 ChosenNone -> 有效資料夾非阻塞 Task 匯入 4 張（含 PNG / JPG / WEBP / JFIF）
            AtomicInteger chosenNonePopups = new AtomicInteger(0);
            AtomicReference<AddTagController> addTagRef = new AtomicReference<>();
            runOnFxAndWait(() -> {
                URL addTagUrl = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/AddTag.fxml"));
                FXMLLoader loader = new FXMLLoader(addTagUrl);
                loader.setControllerFactory(type -> new AddTagController(
                        firstSessionContainer.getImageImportService(),
                        firstSessionContainer.getTagUpdateService(),
                        firstSessionContainer.getAiTaskScheduler(),
                        path -> chosenNonePopups.incrementAndGet(),
                        () -> {},
                        () -> {},
                        () -> invokePrivate(firstMainRef.get(), "handleAddTagCompleted"),
                        false));
                loader.load();
                AddTagController addTag = loader.getController();
                addTagRef.set(addTag);

                TextField folderField = getField(addTag, "folderPathField", TextField.class);
                RadioButton includeSubRadio = getField(addTag, "includeSubfoldersRadio", RadioButton.class);
                Button part1Confirm = getField(addTag, "part1ConfirmButton", Button.class);

                // 情境 1：空資料夾 -> ChosenNone 彈出且留於 part1
                folderField.setText(emptyFolder.toString());
                part1Confirm.fire();
                assertEquals(1, chosenNonePopups.get());
                assertTrue(getField(addTag, "part1Pane", VBox.class).isVisible());

                // 情境 2：含子資料夾匯入 4 張圖片
                folderField.setText(galleryFolder.toString());
                includeSubRadio.setSelected(true);
                part1Confirm.fire();
                return null;
            });

            awaitFxCondition(
                    () -> getField(addTagRef.get(), "part2Pane", VBox.class).isVisible()
                            && !addTagRef.get().isImportingInProgress(),
                    Duration.ofSeconds(5));

            runOnFxAndWait(() -> {
                AddTagController addTag = addTagRef.get();
                TextField newTagField = getField(addTag, "newTagField", TextField.class);
                Button part2Confirm = getField(addTag, "part2ConfirmButton", Button.class);
                newTagField.setText("厚塗");
                part2Confirm.fire();

                // AddTag(part2) 關閉後主視窗自動切換至 Sorted.fxml
                assertEquals(Main.SORTED_FXML, firstMainRef.get().getActiveMainViewFxml());
                assertNotNull(firstMainRef.get().getActiveSortedController());
                return null;
            });

            awaitFxCondition(
                    () -> !firstScheduler.isRunning()
                            && firstSessionContainer.getAiStatusState().getStatus() == SystemStatus.STAY
                            && firstSessionContainer.getBasicInfoRepo().countByStatus(ImageStatus.DONE) == 4L,
                    Duration.ofSeconds(10));
            flushFxQueue();

            assertEquals(AITaskSchedulerImpl.CPU_VISION_MICRO_BATCH, firstScheduler.getLastVisionMicroBatchSize());
            assertTrue(firstSessionContainer.getAiStatusState().hasCpuWarningBeenShownThisSession());

            // ==================== 第二階段（AC-B3）：手動編輯標籤（不改原圖）-> 新增全域標籤補算保留手動標記 ====================
            List<TagInfo> allTags = firstSessionContainer.getTagUpdateService().getAllTags();
            TagInfo girlTag = allTags.stream().filter(t -> "少女".equals(t.getTagName())).findFirst().orElseThrow();
            TagInfo beachTag = allTags.stream().filter(t -> "泳裝".equals(t.getTagName())).findFirst().orElseThrow();
            TagInfo nightTag = allTags.stream().filter(t -> "星空".equals(t.getTagName())).findFirst().orElseThrow();

            String img1Hash = firstSessionContainer.getBasicInfoRepo().findAll().stream()
                    .filter(info -> info.getFilePath().endsWith("girl_beach.png"))
                    .findFirst()
                    .orElseThrow()
                    .getImageHash();

            // 先將 AI 初始推論結果固定為：少女=false、海灘=true、夜景=false（IsManual=0），
            // 再由使用者透過 Modifier4IMGController 手動新增「少女」「夜景」並手動取消「海灘」（皆寫入 IsManual = 1）
            firstSessionContainer.getImageTagRepo().upsertBackgroundBatch(List.of(
                    new ImageTagMatch(img1Hash, girlTag.getTagId(), false),
                    new ImageTagMatch(img1Hash, beachTag.getTagId(), true),
                    new ImageTagMatch(img1Hash, nightTag.getTagId(), false)));

            runOnFxAndWait(() -> {
                URL modUrl = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/Modifier4IMG.fxml"));
                FXMLLoader modLoader = new FXMLLoader(modUrl);
                modLoader.setControllerFactory(type -> new Modifier4IMGController(
                        firstSessionContainer.getModifier4IMGService(),
                        img1Hash,
                        () -> invokePrivate(firstMainRef.get(), "handleImageTagsSaved"),
                        () -> {}));
                modLoader.load();
                Modifier4IMGController modController = modLoader.getController();

                @SuppressWarnings("unchecked")
                Map<Integer, Boolean> draftMap = getField(modController, "draftMatchByTagId", Map.class);
                draftMap.put(girlTag.getTagId(), true);
                draftMap.put(beachTag.getTagId(), false);
                draftMap.put(nightTag.getTagId(), true);
                invokePrivate(modController, "handleSaveChanges");
                return null;
            });

            // 驗證原圖內容與修改時間完全未被更動
            assertArrayEquals(originalImg1Bytes, Files.readAllBytes(img1), "原始圖檔內容絕不可被修改");
            assertEquals(fixedLastModified, Files.getLastModifiedTime(img1), "原始圖檔修改時間絕不可被更動");

            // 重新搜尋 (少女 AND 夜景) 應命中 img1；搜尋 (少女 AND 海灘) 不應包含手動取消海灘之 img1
            SearchQuery girlAndNight = new SearchQuery(List.of(
                    new SearchCondition(List.of(girlTag.getTagId(), nightTag.getTagId()))));
            assertTrue(firstSessionContainer.getSearchService().searchDoneImages(girlAndNight).stream()
                    .anyMatch(i -> img1Hash.equals(i.getImageHash())));

            SearchQuery girlAndBeach = new SearchQuery(List.of(
                    new SearchCondition(List.of(girlTag.getTagId(), beachTag.getTagId()))));
            assertFalse(firstSessionContainer.getSearchService().searchDoneImages(girlAndBeach).stream()
                    .anyMatch(i -> img1Hash.equals(i.getImageHash())));

            // 新增全域標籤「海灘夜景」-> 既有 4 張 done 轉為 need update，觸發階段三快取向量補算（跳過 Vision Encoder）
            int visionBatchesBeforeTagAdd = firstScheduler.getVisionBatchesProcessed();
            Optional<TagInfo> cyberTag = firstSessionContainer.getTagUpdateService().addGlobalTag("海灘夜景");
            assertTrue(cyberTag.isPresent());
            assertEquals(4L, firstSessionContainer.getBasicInfoRepo().countByStatus(ImageStatus.NEED_UPDATE));

            firstScheduler.triggerAsync();
            awaitFxCondition(
                    () -> !firstScheduler.isRunning()
                            && firstSessionContainer.getAiStatusState().getStatus() == SystemStatus.STAY
                            && firstSessionContainer.getBasicInfoRepo().countByStatus(ImageStatus.DONE) == 4L,
                    Duration.ofSeconds(10));
            flushFxQueue();

            assertEquals(visionBatchesBeforeTagAdd, firstScheduler.getVisionBatchesProcessed(),
                    "need update 補算必須使用 ImageEmbedding 快取向量並跳過 Vision Encoder");
            assertTrue(firstScheduler.getNeedUpdateBatchesProcessed() >= 1);

            // 驗證手動修改／取消之標籤完全保留（IsManual = true）且新標籤已補算完成
            List<ImageTagInfo> img1TagsAfterBackfill =
                    firstSessionContainer.getModifier4IMGService().getTagsForImage(img1Hash);
            assertTrue(img1TagsAfterBackfill.stream()
                    .anyMatch(t -> t.getTagId() == beachTag.getTagId() && !t.isMatch() && t.isManual()));
            assertTrue(img1TagsAfterBackfill.stream()
                    .anyMatch(t -> t.getTagId() == nightTag.getTagId() && t.isMatch() && t.isManual()));
            assertTrue(img1TagsAfterBackfill.stream()
                    .anyMatch(t -> t.getTagId() == cyberTag.get().getTagId()));
        } finally {
            runOnFxAndWait(() -> {
                if (firstMainRef.get() != null) {
                    firstMainRef.get().stop();
                }
                return null;
            });
        }

        // ==================== 第三階段（AC-B4）：關閉期間放入 2 張新圖片 -> 重啟軟體自動增量掃描與主網格刷新 ====================
        TestImageFixtures.writePng(galleryFolder.resolve("added_after_close_1.png"), 220, 160, Color.PINK);
        TestImageFixtures.writeJpeg(subFolder.resolve("added_after_close_2.jpg"), 220, 160, Color.YELLOW);

        ServiceContainer secondSessionContainer = createRealContainerWithModels(appData, modelDir, false, 15L);
        StartupServiceImpl secondStartup = (StartupServiceImpl) secondSessionContainer.getStartupService();
        AITaskSchedulerImpl secondScheduler = (AITaskSchedulerImpl) secondSessionContainer.getAiTaskScheduler();
        AtomicReference<Main> secondMainRef = new AtomicReference<>();
        AtomicBoolean observedIncrementalNotice = new AtomicBoolean(false);

        secondSessionContainer.getAiStatusState().incrementalScanNoticeVisibleProperty().addListener(
                (obs, oldVal, newVal) -> {
                    if (Boolean.TRUE.equals(newVal)) {
                        observedIncrementalNotice.set(true);
                    }
                });

        try {
            runOnFxAndWait(() -> {
                Main restartedApp = new Main();
                secondMainRef.set(restartedApp);
                restartedApp.startWithServices(new Stage(), secondSessionContainer, false);

                // 非首次啟動立即載入 Sorted.fxml，且背景已觸發 StartupService [入口 A]
                assertEquals(Main.SORTED_FXML, restartedApp.getActiveMainViewFxml());
                assertNotNull(restartedApp.getActiveSortedController());
                return null;
            });

            awaitFxCondition(
                    () -> !secondStartup.isRunning()
                            && !secondScheduler.isRunning()
                            && secondSessionContainer.getAiStatusState().getStatus() == SystemStatus.STAY
                            && secondSessionContainer.getBasicInfoRepo().countByStatus(ImageStatus.DONE) == 6L,
                    Duration.ofSeconds(12));
            flushFxQueue();

            runOnFxAndWait(() -> {
                SortedController sorted = secondMainRef.get().getActiveSortedController();
                Label imageCountLabel = getField(sorted, "imageCountLabel", Label.class);
                HBox progressRow = getField(sorted, "progressRow", HBox.class);
                Label noticeLabel = getField(sorted, "incrementalNoticeLabel", Label.class);

                assertTrue(observedIncrementalNotice.get(), "重啟發現新圖時應更新增量掃描提示");
                assertFalse(progressRow.isVisible(), "算完回到 stay 後應隱藏進度條");
                assertFalse(noticeLabel.isVisible(), "算完回到 stay 後應隱藏增量提示");
                assertEquals("共 6 張圖片", imageCountLabel.getText(), "回到 stay 時主網格應自動刷新呈現新增圖片");
                return null;
            });
        } finally {
            runOnFxAndWait(() -> {
                if (secondMainRef.get() != null) {
                    secondMainRef.get().stop();
                }
                return null;
            });
        }
    }

    @Test
    void acB2_streamingMidCalculationSearch_noGridRedrawDuringLoading_andAutoRefreshOnStay() throws Exception {
        Path appData = tempDir.resolve("streaming-appdata");
        Path modelDir = createTestModelDir(tempDir.resolve("streaming-models"));
        Path imgDir = Files.createDirectories(tempDir.resolve("StreamingBatch"));

        // 建立 12 張真實圖片，使用 CPU 模式（micro-batch = 4，共 3 批）並於每批加微幅延遲以穩定驗證 loading 期間即時 Search
        ServiceContainer container = createRealContainerWithModels(appData, modelDir, true, 45L);
        container.getTagUpdateService().initDefaultTags();
        container.getSettingService().markFirstTimeCompleted();

        for (int i = 1; i <= 12; i++) {
            TestImageFixtures.writePng(imgDir.resolve("stream_" + i + ".png"), 96, 96, new Color(18 * i, 100, 150));
        }
        container.getImageImportService().importFolder(imgDir.toString(), ScanScope.CURRENT_FOLDER_ONLY);

        AIStatusState statusState = container.getAiStatusState();
        AITaskSchedulerImpl scheduler = (AITaskSchedulerImpl) container.getAiTaskScheduler();
        AtomicInteger sortFullCallsDuringLoading = new AtomicInteger(0);
        CountDownLatch firstBatchDoneLatch = new CountDownLatch(1);
        AtomicInteger midFlightDoneSearchCount = new AtomicInteger(0);

        com.hashloom.service.Sort baseSort = container.getSortService();
        com.hashloom.service.Sort observingSort = new com.hashloom.service.Sort() {
            @Override
            public boolean isLibraryEmpty() {
                return baseSort.isLibraryEmpty();
            }

            @Override
            public List<ImageInfo> getSortedImages(SortMode sortMode) {
                if (statusState.getStatus() == SystemStatus.LOADING) {
                    sortFullCallsDuringLoading.incrementAndGet();
                }
                return baseSort.getSortedImages(sortMode);
            }

            @Override
            public List<ImageInfo> getSortedImagesByHashes( java.util.Collection<String> imageHashes, SortMode sortMode) {
                return baseSort.getSortedImagesByHashes(imageHashes, sortMode);
            }

            @Override
            public List<ImageInfo> sortImages(List<ImageInfo> images, SortMode sortMode) {
                return baseSort.sortImages(images, sortMode);
            }
        };

        AtomicReference<SortedController> sortedRef = new AtomicReference<>();
        AtomicReference<SearchController> searchRef = new AtomicReference<>();

        try {
            runOnFxAndWait(() -> {
                URL sortedUrl = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/Sorted.fxml"));
                FXMLLoader sortedLoader = new FXMLLoader(sortedUrl);
                sortedLoader.setControllerFactory(type -> new SortedController(
                        observingSort,
                        container.getDisplayHelper(),
                        statusState,
                        () -> {}, () -> {}, () -> {}, () -> {}, img -> {}, () -> {}));
                sortedLoader.load();
                SortedController sorted = sortedLoader.getController();
                sortedRef.set(sorted);

                URL searchUrl = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/Search.fxml"));
                FXMLLoader searchLoader = new FXMLLoader(searchUrl);
                searchLoader.setControllerFactory(type -> new SearchController(
                        container.getSearchService(),
                        sorted::applySearchResults,
                        sorted::clearSearchFilter,
                        () -> {}));
                searchLoader.load();
                searchRef.set(searchLoader.getController());

                statusState.processedCountProperty().addListener((obs, oldVal, newVal) -> {
                    if (newVal.intValue() >= 4
                            && statusState.getStatus() == SystemStatus.LOADING
                            && firstBatchDoneLatch.getCount() > 0) {
                        List<ImageInfo> midMatches = container.getSearchService().searchDoneImages(SearchQuery.empty());
                        midFlightDoneSearchCount.set(midMatches.size());
                        firstBatchDoneLatch.countDown();
                    }
                });

                scheduler.triggerAsync();
                return null;
            });

            assertTrue(firstBatchDoneLatch.await(8, TimeUnit.SECONDS), "應於 loading 期間完成第一批（>=4 張）並可即時查詢");
            assertTrue(midFlightDoneSearchCount.get() >= 4 && midFlightDoneSearchCount.get() < 12,
                    "loading 期間 Search 應能即時篩選出已算完批次且無須等待全數完成");

            awaitFxCondition(
                    () -> !scheduler.isRunning()
                            && statusState.getStatus() == SystemStatus.STAY
                            && container.getBasicInfoRepo().countByStatus(ImageStatus.DONE) == 12L,
                    Duration.ofSeconds(12));
            flushFxQueue();

            assertEquals(0, sortFullCallsDuringLoading.get(), "loading 期間絕不可因進度更新重繪全庫網格");
            assertEquals(3, scheduler.getVisionBatchesProcessed(), "12 張圖片於 CPU micro-batch=4 應分 3 批處理");

            runOnFxAndWait(() -> {
                sortedRef.get().dispose();
                return null;
            });
        } finally {
            container.shutdown();
        }
    }

    @Test
    void acB6_and_acB7_realSqlite1000SearchUnder1s_and600EqualWidthSortLayoutUnder2s() {
        ServiceContainer container = ServiceContainer.createInDirectory(tempDir.resolve("perf-appdata"));
        try {
            container.getTagUpdateService().initDefaultTags();
            List<TagInfo> tags = container.getTagUpdateService().getAllTags();
            TagInfo girlTag = tags.stream().filter(t -> "少女".equals(t.getTagName())).findFirst().orElseThrow();
            TagInfo beachTag = tags.stream().filter(t -> "泳裝".equals(t.getTagName())).findFirst().orElseThrow();

            List<ImageInfo> thousandImages = new ArrayList<>(1000);
            List<ImageTagMatch> tagMatches = new ArrayList<>(2000);
            LocalDateTime baseTime = LocalDateTime.of(2026, 1, 1, 0, 0);
            for (int i = 1; i <= 1000; i++) {
                String hash = String.format("perf-sha256-%04d", i);
                thousandImages.add(new ImageInfo(
                        hash,
                        null,
                        null,
                        "C:\\PerfGallery\\img_" + i + ".jpg",
                        baseTime.plusMinutes(i),
                        800 + (i % 5) * 120,
                        1200 + (i % 4) * 160,
                        ImageStatus.DONE));
                boolean matchesBoth = i <= 200;
                tagMatches.add(new ImageTagMatch(hash, girlTag.getTagId(), matchesBoth || (i % 3 == 0)));
                tagMatches.add(new ImageTagMatch(hash, beachTag.getTagId(), matchesBoth));
            }
            container.getBasicInfoRepo().insertIgnoreAll(thousandImages);
            container.getImageTagRepo().upsertBackgroundBatch(tagMatches);

            // AC-B6：1,000 張已完成圖片篩選 200 張符合（少女 AND 海灘），須於 1 秒內完成
            SearchQuery query = new SearchQuery(List.of(
                    new SearchCondition(List.of(girlTag.getTagId(), beachTag.getTagId()))));
            long searchStart = System.nanoTime();
            List<ImageInfo> matched = container.getSearchService().searchDoneImages(query);
            long searchElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - searchStart);

            assertEquals(200, matched.size());
            assertTrue(searchElapsedMs < 1000L, "AC-B6：1,000 張圖片條件篩選耗時應 < 1000ms，實際：" + searchElapsedMs + "ms");

            // AC-B7：600 張圖片等寬排序與排版計算，須於 2 秒內完成
            long sortStart = System.nanoTime();
            List<ImageInfo> sortedAll = container.getSortService().getSortedImages(SortMode.EQUAL_WIDTH);
            List<DisplayTile> layoutTiles = container.getDisplayHelper().calculateLayout(
                    sortedAll.subList(0, 600), SortMode.EQUAL_WIDTH, 1140.0, 16.0);
            long sortElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sortStart);

            assertEquals(600, layoutTiles.size());
            assertTrue(sortElapsedMs < 2000L, "AC-B7：600 張圖片等寬排序與排版耗時應 < 2000ms，實際：" + sortElapsedMs + "ms");
        } finally {
            container.shutdown();
        }
    }

    private static Path createTestModelDir(Path modelDir) throws IOException {
        SigLIPTestFixtures.writeVisionOnnxModel(modelDir.resolve("vision_model.onnx"), 32, 8, "image_embeds", false);
        SigLIPTestFixtures.writeTextOnnxModel(modelDir.resolve("text_model.onnx"), 64, 8, "text_embeds", true);
        SigLIPTestFixtures.writeHuggingFaceTokenizerJson(modelDir.resolve("tokenizer.json"));
        return modelDir;
    }

    private static ServiceContainer createRealContainerWithModels(
            Path appData,
            Path modelDir,
            boolean cpuFallback,
            long perVisionBatchDelayMs) {
        HardwareDetector detector = new HardwareDetector(-1) {
            @Override
            public DetectionResult detect() {
                return cpuFallback ? DetectionResult.cpu() : DetectionResult.gpu();
            }
        };
        SigLIPInference sigLip = new SigLIPInference(
                modelDir.resolve("vision_model.onnx"),
                modelDir.resolve("text_model.onnx"),
                modelDir.resolve("tokenizer.json")) {
            @Override
            public synchronized List<float[]> inferImageEmbeddingsFromPreprocessed(List<float[]> preprocessedImages)
                    throws OrtException {
                if (perVisionBatchDelayMs > 0L) {
                    try {
                        Thread.sleep(perVisionBatchDelayMs);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.inferImageEmbeddingsFromPreprocessed(preprocessedImages);
            }
        };
        return ServiceContainer.createInDirectory(appData, detector, sigLip, new GetTagBoolean());
    }

    private static void invokePrivate(Object target, String methodName) {
        try {
            var method = target.getClass().getDeclaredMethod(methodName);
            method.setAccessible(true);
            method.invoke(target);
        } catch (ReflectiveOperationException ex) {
            throw new RuntimeException(ex);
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
        assertTrue(latch.await(15, TimeUnit.SECONDS), "FX 執行緒等待逾時");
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
