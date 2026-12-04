package com.hashloom.service.impl;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ImageTagInfo;
import com.hashloom.model.ScanScope;
import com.hashloom.model.SearchCondition;
import com.hashloom.model.SearchQuery;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ConfigManager;
import com.hashloom.repository.EmbeddingRepo;
import com.hashloom.repository.ImageTagMatch;
import com.hashloom.repository.ImageTagRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.AITaskScheduler;
import com.hashloom.service.GetEXIF;
import com.hashloom.service.GetHash;
import com.hashloom.service.GetTagBoolean;
import com.hashloom.service.HashTool;
import com.hashloom.service.ImageImport;
import com.hashloom.service.Modifier4IMG;
import com.hashloom.service.Search;
import com.hashloom.service.TagUpdate;
import com.hashloom.service.TestImageFixtures;
import com.hashloom.state.AIStatusState;
import com.hashloom.ui.controller.AddTagController;
import com.hashloom.ui.controller.Modifier4IMGController;
import com.hashloom.ui.controller.SearchController;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 階段 4-1 整合測試：串接真實 SQLite 4 張資料表 Repo、ImageImportImpl、GetTagBoolean
 * 與 TagUpdateImpl、Modifier4IMGImpl、SearchImpl（含對應 JavaFX Controller 互動驗證）。
 */
class TagServicesIntegrationTest {

    @TempDir
    Path tempDir;

    private SQLiteConnection sqliteConnection;
    private BasicInfoRepo basicInfoRepo;
    private TagDefRepo tagDefRepo;
    private ImageTagRepo imageTagRepo;
    private EmbeddingRepo embeddingRepo;
    private ImageImport imageImport;
    private TagUpdate tagUpdate;
    private Modifier4IMG modifier4IMG;
    private Search search;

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
        sqliteConnection = SQLiteConnection.inDirectory(appData);
        sqliteConnection.initialize();

        basicInfoRepo = new BasicInfoRepo(sqliteConnection);
        tagDefRepo = new TagDefRepo(sqliteConnection);
        imageTagRepo = new ImageTagRepo(sqliteConnection);
        embeddingRepo = new EmbeddingRepo(sqliteConnection);

        ConfigManager configManager = ConfigManager.inDirectory(appData);
        imageImport = new ImageImportImpl(new GetEXIF(), new GetHash(new HashTool()), basicInfoRepo, configManager);
        tagUpdate = new TagUpdateImpl(sqliteConnection, tagDefRepo, basicInfoRepo);
        modifier4IMG = new Modifier4IMGImpl(basicInfoRepo, tagDefRepo, imageTagRepo);
        search = new SearchImpl(tagDefRepo, imageTagRepo, basicInfoRepo);
    }

    @Test
    void closedLoop_acB2AndAcB3_defaultSeed_multiConditionSearch_manualOverride_newGlobalTagAndBackfill()
            throws Exception {
        // 1. 首次啟動寫入預設標籤（IsDefault = 1, TextVector = NULL）
        tagUpdate.initDefaultTags();
        List<TagInfo> defaultTags = tagUpdate.getAllTags();
        assertEquals(TagUpdateImpl.DEFAULT_TAG_NAMES.size(), defaultTags.size());
        TagInfo girl = findTagByName(defaultTags, "少女");
        TagInfo beach = findTagByName(defaultTags, "風景");
        TagInfo swimsuit = findTagByName(defaultTags, "泳裝");
        TagInfo night = findTagByName(defaultTags, "星空");

        // 2. 匯入 4 張真實圖片檔案（初始 Status = 'not yet'）
        Path gallery = Files.createDirectories(tempDir.resolve("ArtistRefs"));
        Path p1 = TestImageFixtures.writePng(gallery.resolve("01_beach_girl.png"), 320, 240, Color.CYAN);
        Path p2 = TestImageFixtures.writeJpeg(gallery.resolve("02_swimsuit_girl.jpg"), 300, 400, Color.ORANGE);
        Path p3 = TestImageFixtures.writeWebpVp8l(gallery.resolve("03_landscape.webp"), 400, 250);
        Path p4 = TestImageFixtures.writePng(gallery.resolve("04_pending_sketch.png"), 256, 256, Color.GRAY);

        FileTime p1FixedMtime = FileTime.from(Instant.parse("2026-01-10T10:00:00Z"));
        Files.setLastModifiedTime(p1, p1FixedMtime);
        byte[] p1OriginalBytes = Files.readAllBytes(p1);

        List<ImageInfo> imported = imageImport.importFolder(gallery.toString(), ScanScope.CURRENT_FOLDER_ONLY);
        assertEquals(4, imported.size());
        String hash1 = findHashByFileName(imported, "01_beach_girl.png");
        String hash2 = findHashByFileName(imported, "02_swimsuit_girl.jpg");
        String hash3 = findHashByFileName(imported, "03_landscape.webp");
        String hash4 = findHashByFileName(imported, "04_pending_sketch.png");

        // 尚未算完前 Search 回傳空清單
        assertTrue(search.searchDoneImages(SearchQuery.empty()).isEmpty());

        // 3. 模擬完成預設標籤文字向量計算，並先算完前 3 張圖片（留第 4 張維持 not yet，驗證 AC-B2 邊算邊用）
        for (TagInfo tag : defaultTags) {
            tagDefRepo.updateTextVector(tag.getTagId(), new float[]{1.0f, 0.0f, 0.0f, 0.0f});
        }
        embeddingRepo.upsertAll(Map.of(
                hash1, new float[]{1.0f, 0.0f, 0.0f, 0.0f},
                hash2, new float[]{0.8f, 0.6f, 0.0f, 0.0f},
                hash3, new float[]{0.0f, 1.0f, 0.0f, 0.0f}));

        seedImageMatches(hash1, defaultTags, Set.of(girl.getTagId(), beach.getTagId()));
        seedImageMatches(hash2, defaultTags, Set.of(girl.getTagId(), swimsuit.getTagId()));
        seedImageMatches(hash3, defaultTags, Set.of(beach.getTagId()));
        basicInfoRepo.updateStatusAll(List.of(hash1, hash2, hash3), ImageStatus.DONE);

        // AC-B2：第 4 張仍為 not yet 時，Search 可立即篩選已 done 的前 3 張
        assertEquals(3, search.searchDoneImages(SearchQuery.empty()).size());

        // PRD [cite1] 多條件組合搜尋：(少女 AND 泳裝) OR (少女 AND 海灘) -> 命中 hash1 與 hash2
        SearchQuery cite1Query = new SearchQuery(List.of(
                new SearchCondition(List.of(girl.getTagId(), swimsuit.getTagId())),
                new SearchCondition(List.of(girl.getTagId(), beach.getTagId()))));
        assertEquals(
                List.of(hash1, hash2),
                search.searchDoneImages(cite1Query).stream().map(ImageInfo::getImageHash).toList());

        // 4. AC-B3 #2：透過 Modifier4IMG 對 hash1 手動取消「海灘」、手動勾選「夜景」
        modifier4IMG.updateManualTags(hash1, Map.of(
                beach.getTagId(), false,
                night.getTagId(), true));

        // 重新搜尋：(少女 AND 海灘) 已無結果；(少女 AND 夜景) 立即找到 hash1；且硬碟檔案完全未變動
        assertTrue(search.searchDoneImages(new SearchQuery(List.of(
                new SearchCondition(List.of(girl.getTagId(), beach.getTagId()))))).isEmpty());
        assertEquals(
                List.of(hash1),
                search.searchDoneImages(new SearchQuery(List.of(
                        new SearchCondition(List.of(girl.getTagId(), night.getTagId())))))
                        .stream().map(ImageInfo::getImageHash).toList());
        assertEquals(p1FixedMtime, Files.getLastModifiedTime(p1));
        assertArrayEquals(p1OriginalBytes, Files.readAllBytes(p1));

        // 5. AC-B3 #3：透過 TagUpdate 新增全域標籤「海灘日落」
        // 單一交易內寫入 TextVector = NULL，且僅將 3 張 done 改為 need update，第 4 張 not yet 保持不變
        Optional<TagInfo> cyberOpt = tagUpdate.addGlobalTag("  海灘日落  ");
        assertTrue(cyberOpt.isPresent());
        TagInfo cyber = cyberOpt.get();
        assertEquals("海灘日落", cyber.getTagName());
        assertFalse(cyber.isDefault());
        assertEquals(List.of(cyber), tagDefRepo.findWithoutTextVector());
        assertEquals(3L, basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE));
        assertEquals(1L, basicInfoRepo.countByStatus(ImageStatus.NOT_YET));
        assertEquals(ImageStatus.NOT_YET, basicInfoRepo.findByImageHash(hash4).orElseThrow().getStatus());

        // 處於 need update 期間，Search 嚴格限定 Status = 'done'，因此回傳空清單
        assertTrue(search.searchDoneImages(SearchQuery.empty()).isEmpty());

        // 6. 模擬背景階段一 + 階段三（以 EmbeddingRepo 快取向量 + GetTagBoolean 計算新標籤並透過防覆寫 Upsert 回寫）
        float[] cyberTextVec = new float[]{1.0f, 0.0f, 0.0f, 0.0f};
        assertTrue(tagDefRepo.updateTextVector(cyber.getTagId(), cyberTextVec));

        GetTagBoolean tagEvaluator = new GetTagBoolean();
        Map<String, float[]> cachedVectors = embeddingRepo.findByImageHashes(List.of(hash1, hash2, hash3));
        List<ImageTagMatch> backfillMatches = new ArrayList<>();
        for (Map.Entry<String, float[]> entry : cachedVectors.entrySet()) {
            boolean matchedCyber = tagEvaluator.isMatch(entry.getValue(), cyberTextVec);
            backfillMatches.add(new ImageTagMatch(entry.getKey(), cyber.getTagId(), matchedCyber));
            // 故意連同舊標籤再次批次寫入，驗證 IsManual = 1 絕不被覆蓋
            backfillMatches.add(new ImageTagMatch(entry.getKey(), beach.getTagId(), true));
            backfillMatches.add(new ImageTagMatch(entry.getKey(), night.getTagId(), false));
        }
        imageTagRepo.upsertBackgroundBatch(backfillMatches);
        basicInfoRepo.updateStatusAll(List.of(hash1, hash2, hash3), ImageStatus.DONE);

        // 驗證新標籤「賽博龐克」可正常篩選（hash1 點積 1.0 -> 匹配；hash3 點積 0.0 -> 不匹配），且 hash1 手動修改完全保留
        List<String> cyberMatchedHashes = search.searchDoneImages(new SearchQuery(List.of(
                new SearchCondition(List.of(cyber.getTagId()))))).stream().map(ImageInfo::getImageHash).toList();
        assertTrue(cyberMatchedHashes.contains(hash1));
        assertFalse(cyberMatchedHashes.contains(hash3));

        List<ImageTagInfo> hash1FinalTags = modifier4IMG.getTagsForImage(hash1);
        assertEquals(TagUpdateImpl.DEFAULT_TAG_NAMES.size() + 1, hash1FinalTags.size());
        ImageTagInfo beachState = hash1FinalTags.stream()
                .filter(t -> t.getTagId() == beach.getTagId()).findFirst().orElseThrow();
        ImageTagInfo nightState = hash1FinalTags.stream()
                .filter(t -> t.getTagId() == night.getTagId()).findFirst().orElseThrow();
        assertFalse(beachState.isMatch(), "手動取消之『海灘』標籤不可被背景補算覆蓋");
        assertTrue(beachState.isManual());
        assertTrue(nightState.isMatch(), "手動新增之『夜景』標籤不可被背景補算覆蓋");
        assertTrue(nightState.isManual());
    }

    @Test
    void fxControllers_wireSeamlesslyWithRealTagUpdateModifierAndSearch() throws Exception {
        tagUpdate.initDefaultTags();
        List<TagInfo> defaults = tagUpdate.getAllTags();
        TagInfo girl = findTagByName(defaults, "少女");
        TagInfo beach = findTagByName(defaults, "星空");

        Path imgFile = TestImageFixtures.writePng(tempDir.resolve("fx/sample.png"), 200, 150, Color.BLUE);
        List<ImageInfo> imported = imageImport.importFiles(List.of(imgFile.toString()));
        String imgHash = imported.get(0).getImageHash();
        imageTagRepo.upsertBackgroundBatch(List.of(
                new ImageTagMatch(imgHash, girl.getTagId(), true),
                new ImageTagMatch(imgHash, beach.getTagId(), false)));
        basicInfoRepo.updateStatus(imgHash, ImageStatus.DONE);

        AtomicInteger schedulerTriggerCount = new AtomicInteger(0);
        AIStatusState statusState = new AIStatusState();
        AITaskScheduler spyScheduler = new AITaskScheduler() {
            @Override
            public void triggerAsync() {
                schedulerTriggerCount.incrementAndGet();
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

        // 1. Modifier4IMGController 串接真實 Modifier4IMGImpl：讀取並手動勾選「海灘」後儲存至 SQLite
        runOnFxAndWait(() -> {
            URL modUrl = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/Modifier4IMG.fxml"));
            FXMLLoader modLoader = new FXMLLoader(modUrl);
            Parent modRoot = modLoader.load();
            assertNotNull(modRoot);
            Modifier4IMGController modController = modLoader.getController();

            AtomicInteger savedCallbacks = new AtomicInteger(0);
            modController.initializeContext(modifier4IMG, imgHash, savedCallbacks::incrementAndGet, () -> {});

            FlowPane allTagsPane = getField(modController, "allTagsFlowPane", FlowPane.class);
            assertEquals(TagUpdateImpl.DEFAULT_TAG_NAMES.size(), allTagsPane.getChildren().size());

            ToggleButton beachChip = allTagsPane.getChildren().stream()
                    .filter(ToggleButton.class::isInstance)
                    .map(ToggleButton.class::cast)
                    .filter(btn -> btn.getText().startsWith("星空"))
                    .findFirst()
                    .orElseThrow();
            assertFalse(beachChip.isSelected());
            beachChip.fire(); // 勾選「海灘」

            Button saveBtn = getField(modController, "saveButton", Button.class);
            assertFalse(saveBtn.isDisable());
            saveBtn.fire();

            assertEquals(1, savedCallbacks.get());
            return null;
        });

        ImageTagInfo persistedBeach = imageTagRepo.find(imgHash, beach.getTagId()).orElseThrow();
        assertTrue(persistedBeach.isMatch());
        assertTrue(persistedBeach.isManual());

        // 2. SearchController 串接真實 SearchImpl：執行 (少女 AND 海灘) 篩選命中剛手動編輯之圖片
        AtomicReference<List<ImageInfo>> searchCallbackResults = new AtomicReference<>(List.of());
        runOnFxAndWait(() -> {
            URL searchUrl = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/Search.fxml"));
            FXMLLoader searchLoader = new FXMLLoader(searchUrl);
            Parent searchRoot = searchLoader.load();
            assertNotNull(searchRoot);
            SearchController searchController = searchLoader.getController();

            searchController.initializeContext(
                    search,
                    (results, summary) -> searchCallbackResults.set(results),
                    () -> {},
                    () -> {});

            VBox conditionsContainer = getField(searchController, "conditionsContainer", VBox.class);
            HBox firstRow = (HBox) conditionsContainer.getChildren().get(0);
            VBox firstCard = (VBox) firstRow.getChildren().get(0);
            FlowPane cardTagsPane = (FlowPane) firstCard.getChildren().get(2);

            for (var node : cardTagsPane.getChildren()) {
                if (node instanceof ToggleButton chip
                        && ("#少女".equals(chip.getText()) || "#星空".equals(chip.getText()))) {
                    chip.fire();
                }
            }

            Button applyBtn = getField(searchController, "applySearchButton", Button.class);
            applyBtn.fire();
            return null;
        });

        assertEquals(1, searchCallbackResults.get().size());
        assertEquals(imgHash, searchCallbackResults.get().get(0).getImageHash());

        // 3. AddTagController (part2) 串接真實 TagUpdateImpl：新增全域標籤寫入 SQLite 並將 done 轉為 need update
        runOnFxAndWait(() -> {
            URL addTagUrl = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/AddTag.fxml"));
            FXMLLoader addTagLoader = new FXMLLoader(addTagUrl);
            Parent addTagRoot = addTagLoader.load();
            assertNotNull(addTagRoot);
            AddTagController addTagController = addTagLoader.getController();

            addTagController.initializeContext(
                    imageImport,
                    tagUpdate,
                    spyScheduler,
                    folder -> {},
                    () -> {},
                    () -> {},
                    () -> {},
                    true);

            TextField newTagField = getField(addTagController, "newTagField", TextField.class);
            Button confirmBtn = getField(addTagController, "part2ConfirmButton", Button.class);

            newTagField.setText("厚塗光影");
            confirmBtn.fire();
            return null;
        });

        assertTrue(tagDefRepo.existsByName("厚塗光影"));
        assertEquals(ImageStatus.NEED_UPDATE, basicInfoRepo.findByImageHash(imgHash).orElseThrow().getStatus());
        assertEquals(1, schedulerTriggerCount.get());
    }

    private void seedImageMatches(String imageHash, List<TagInfo> tags, Set<Integer> matchedTagIds) {
        List<ImageTagMatch> rows = new ArrayList<>(tags.size());
        for (TagInfo tag : tags) {
            rows.add(new ImageTagMatch(imageHash, tag.getTagId(), matchedTagIds.contains(tag.getTagId())));
        }
        imageTagRepo.upsertBackgroundBatch(rows);
    }

    private static TagInfo findTagByName(List<TagInfo> tags, String name) {
        return tags.stream()
                .filter(t -> t.getTagName().equals(name))
                .findFirst()
                .orElseThrow();
    }

    private static String findHashByFileName(List<ImageInfo> images, String suffix) {
        return images.stream()
                .filter(img -> img.getFilePath().endsWith(suffix))
                .map(ImageInfo::getImageHash)
                .findFirst()
                .orElseThrow();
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
}
