package com.hashloom.service.impl;

import ai.onnxruntime.OrtException;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ImageTagInfo;
import com.hashloom.model.SystemStatus;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.EmbeddingRepo;
import com.hashloom.repository.ImageTagMatch;
import com.hashloom.repository.ImageTagRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.GetTagBoolean;
import com.hashloom.service.HardwareDetector;
import com.hashloom.service.Modifier4IMG;
import com.hashloom.service.SigLIPInference;
import com.hashloom.service.TagUpdate;
import com.hashloom.service.TestImageFixtures;
import com.hashloom.state.AIStatusState;
import javafx.application.Platform;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 AITaskSchedulerImpl（階段 4-2 背景算圖排程核心）：
 * <ul>
 *   <li>[入口 B] 單例防重入原子鎖與併發重入拒絕</li>
 *   <li>HardwareDetector 分流（GPU micro-batch = 32 / CPU micro-batch = 4）與單次啟動 warningCpuPending 防呆</li>
 *   <li>四階段閉環狀態機（真實 SQLite WAL + 真實 ONNX Runtime + 真實 DJL HuggingFaceTokenizer）：
 *     階段一補算空 TextVector 與漏算一致性補標記、階段二視覺推論與壞檔移除、
 *     階段三固定 256 批次快取補算與缺向量降級回 not yet 及跳回階段一、階段四二次確認</li>
 *   <li>WHERE IsManual = 0 防覆寫寫入（含前景併發手動改標競態保護）</li>
 *   <li>所有 AIStatusState 更新強制走 Platform.runLater，以及 try-finally 釋放 ONNX Session、解鎖與復原 stay</li>
 * </ul>
 */
class AITaskSchedulerImplTest {

    private static final int TEST_IMAGE_SIZE = 32;
    private static final int TEST_SEQ_LEN = 64;
    private static final int TEST_EMBED_DIM = 8;

    @TempDir
    Path tempDir;

    private SQLiteConnection sqliteConnection;
    private BasicInfoRepo basicInfoRepo;
    private TagDefRepo tagDefRepo;
    private ImageTagRepo imageTagRepo;
    private EmbeddingRepo embeddingRepo;
    private TagUpdate tagUpdate;
    private Modifier4IMG modifier4IMG;
    private AIStatusState statusState;

    private Path visionModelPath;
    private Path textModelPath;
    private Path tokenizerPath;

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
    void setUp() throws IOException {
        Path appData = tempDir.resolve("appdata");
        sqliteConnection = SQLiteConnection.inDirectory(appData);
        sqliteConnection.initialize();

        basicInfoRepo = new BasicInfoRepo(sqliteConnection);
        tagDefRepo = new TagDefRepo(sqliteConnection);
        imageTagRepo = new ImageTagRepo(sqliteConnection);
        embeddingRepo = new EmbeddingRepo(sqliteConnection);
        tagUpdate = new TagUpdateImpl(sqliteConnection, tagDefRepo, basicInfoRepo);
        modifier4IMG = new Modifier4IMGImpl(basicInfoRepo, tagDefRepo, imageTagRepo);
        statusState = new AIStatusState();

        Path modelDir = tempDir.resolve("models");
        visionModelPath = writeTestVisionOnnx(modelDir.resolve("vision_model.onnx"), TEST_IMAGE_SIZE, TEST_EMBED_DIM);
        textModelPath = writeTestTextOnnx(modelDir.resolve("text_model.onnx"), TEST_SEQ_LEN, TEST_EMBED_DIM);
        tokenizerPath = writeTestTokenizerJson(modelDir.resolve("tokenizer.json"));
    }

    // ------------------------------------------------------------------ 1. 硬體分流（32 / 4）、CPU 單次警告與 Platform.runLater 驗證

    @Test
    void cpuMode_usesMicroBatch4_triggersWarningCpuOncePerSession_andDispatchesAllStateUpdatesOnFxThread()
            throws Exception {
        tagUpdate.initDefaultTags();

        Path imgDir = Files.createDirectories(tempDir.resolve("cpu_imgs"));
        for (int i = 1; i <= 10; i++) {
            Path file = TestImageFixtures.writePng(imgDir.resolve("img_" + i + ".png"), 48, 48, new Color(i * 20, 80, 160));
            basicInfoRepo.insertIgnore(new ImageInfo(
                    "cpu-hash-" + i,
                    file.toString(),
                    LocalDateTime.of(2026, 7, 1, 10, i),
                    48,
                    48,
                    ImageStatus.NOT_YET));
        }

        AtomicBoolean allMutationsOnFxThread = new AtomicBoolean(true);
        AtomicInteger warningPendingCount = new AtomicInteger(0);
        AtomicInteger loadingToStayCount = new AtomicInteger(0);
        List<SystemStatus> observedStatuses = Collections.synchronizedList(new ArrayList<>());
        List<Integer> observedProcessedCounts = Collections.synchronizedList(new ArrayList<>());

        runOnFxAndWait(() -> {
            statusState.statusProperty().addListener((obs, oldVal, newVal) -> {
                if (!Platform.isFxApplicationThread()) {
                    allMutationsOnFxThread.set(false);
                }
                observedStatuses.add(newVal);
                if (oldVal == SystemStatus.LOADING && newVal == SystemStatus.STAY) {
                    loadingToStayCount.incrementAndGet();
                }
            });
            statusState.processedCountProperty().addListener((obs, oldVal, newVal) -> {
                if (!Platform.isFxApplicationThread()) {
                    allMutationsOnFxThread.set(false);
                }
                if (newVal.intValue() > 0) {
                    observedProcessedCounts.add(newVal.intValue());
                }
            });
            statusState.totalCountProperty().addListener((obs, oldVal, newVal) -> {
                if (!Platform.isFxApplicationThread()) {
                    allMutationsOnFxThread.set(false);
                }
            });
            statusState.progressProperty().addListener((obs, oldVal, newVal) -> {
                if (!Platform.isFxApplicationThread()) {
                    allMutationsOnFxThread.set(false);
                }
            });
            statusState.warningCpuPendingProperty().addListener((obs, oldVal, newVal) -> {
                if (!Platform.isFxApplicationThread()) {
                    allMutationsOnFxThread.set(false);
                }
                if (Boolean.TRUE.equals(newVal)) {
                    warningPendingCount.incrementAndGet();
                    statusState.acknowledgeCpuWarning();
                }
            });
            return null;
        });

        HardwareDetector cpuDetector = new StubHardwareDetector(HardwareDetector.DetectionResult.cpu());
        List<Integer> recordedVisionBatchSizes = Collections.synchronizedList(new ArrayList<>());

        try (SigLIPInference realInference = new ObservingSigLIPInference(
                visionModelPath, textModelPath, tokenizerPath, recordedVisionBatchSizes)) {
            AITaskSchedulerImpl scheduler = new AITaskSchedulerImpl(
                    tagDefRepo,
                    basicInfoRepo,
                    imageTagRepo,
                    embeddingRepo,
                    cpuDetector,
                    realInference,
                    new GetTagBoolean(),
                    statusState);

            // 第一輪：10 張 not yet -> CPU micro-batch = 4，應拆分為 4 + 4 + 2 共 3 批
            scheduler.triggerAsync();
            awaitSchedulerIdleAndStay(scheduler, Duration.ofSeconds(10));

            assertEquals(4, scheduler.getLastVisionMicroBatchSize());
            assertEquals(3, scheduler.getVisionBatchesProcessed());
            assertEquals(List.of(4, 4, 2), recordedVisionBatchSizes);
            assertEquals(TagUpdateImpl.DEFAULT_TAG_NAMES.size(), scheduler.getTextVectorsComputedCount());
            assertFalse(tagDefRepo.hasTagsWithoutTextVector());
            assertEquals(10L, basicInfoRepo.countByStatus(ImageStatus.DONE));
            assertEquals(0L, basicInfoRepo.countByStatus(ImageStatus.NOT_YET));
            assertEquals(1, warningPendingCount.get(), "首次於純 CPU 環境啟動排程必須設定 warningCpuPending = true");
            assertTrue(statusState.hasCpuWarningBeenShownThisSession());
            assertFalse(realInference.isLoaded(), "佇列清空回到 stay 後 ONNX Session 與 Tokenizer 必須已釋放");
            assertEquals(1, scheduler.getSessionReleaseCount());

            // 第二輪（同一次軟體啟動期間新增全域標籤觸發補算）-> 絕不可重複觸發第二次 CPU 警告
            Optional<TagInfo> added = tagUpdate.addGlobalTag("風景速寫");
            assertTrue(added.isPresent());

            scheduler.triggerAsync();
            awaitSchedulerIdleAndStay(scheduler, Duration.ofSeconds(10));

            assertEquals(1, warningPendingCount.get(), "同一次軟體啟動期間 warningCpuPending 最多僅能觸發一次");
            assertEquals(3, scheduler.getVisionBatchesProcessed(), "need update 應跳過 Vision Encoder");
            assertEquals(1, scheduler.getNeedUpdateBatchesProcessed());
            assertEquals(10L, basicInfoRepo.countByStatus(ImageStatus.DONE));
            assertFalse(realInference.isLoaded(), "第二輪結束後亦必須釋放 ONNX Session");
            assertEquals(2, scheduler.getSessionReleaseCount());
        }

        assertTrue(allMutationsOnFxThread.get(), "所有 AIStatusState 屬性更新必須 100% 透過 Platform.runLater 於 FX 執行緒執行");
        assertEquals(List.of(4, 8, 10, 10), observedProcessedCounts);
        assertEquals(2, loadingToStayCount.get());
        assertEquals(
                List.of(SystemStatus.LOADING, SystemStatus.STAY, SystemStatus.LOADING, SystemStatus.STAY),
                observedStatuses);
    }

    @Test
    void gpuMode_usesMicroBatch32_andNeverTriggersCpuWarning() throws Exception {
        TagInfo tag = tagDefRepo.insertTag("少女", true).orElseThrow();
        Path imgDir = Files.createDirectories(tempDir.resolve("gpu_imgs"));

        for (int i = 1; i <= 70; i++) {
            Path p = TestImageFixtures.writePng(imgDir.resolve("g_" + i + ".png"), 16, 16, new Color(200, i * 3, 50));
            basicInfoRepo.insertIgnore(new ImageInfo(
                    String.format("gpu-real-hash-%03d", i),
                    p.toString(),
                    LocalDateTime.of(2026, 7, 2, 12, i % 60),
                    16,
                    16,
                    ImageStatus.NOT_YET));
        }

        AIStatusState gpuState = new AIStatusState();
        HardwareDetector gpuDetector = new StubHardwareDetector(HardwareDetector.DetectionResult.gpu());
        List<Integer> batchSizes = Collections.synchronizedList(new ArrayList<>());
        List<HardwareDetector.InferenceMode> requestedModes = Collections.synchronizedList(new ArrayList<>());

        // 使用模擬 GPU Session 載入（委派至本地 CPU ONNX Session 以確保無獨立顯卡之 CI 環境亦可驗證 GPU=32 排程路徑）
        try (SigLIPInference gpuSimulatingInference = new SigLIPInference(visionModelPath, textModelPath, tokenizerPath) {
            @Override
            public synchronized void loadVisionSession(HardwareDetector.InferenceMode mode)
                    throws OrtException, IOException {
                requestedModes.add(mode);
                super.loadVisionSession(HardwareDetector.InferenceMode.CPU);
            }

            @Override
            public synchronized void loadTextSession(HardwareDetector.InferenceMode mode)
                    throws OrtException, IOException {
                requestedModes.add(mode);
                super.loadTextSession(HardwareDetector.InferenceMode.CPU);
            }

            @Override
            public synchronized List<float[]> inferImageEmbeddingsFromPreprocessed(List<float[]> preprocessedImages)
                    throws OrtException {
                batchSizes.add(preprocessedImages.size());
                return super.inferImageEmbeddingsFromPreprocessed(preprocessedImages);
            }
        }) {
            AITaskSchedulerImpl scheduler = new AITaskSchedulerImpl(
                    tagDefRepo,
                    basicInfoRepo,
                    imageTagRepo,
                    embeddingRepo,
                    gpuDetector,
                    gpuSimulatingInference,
                    new GetTagBoolean(),
                    gpuState);

            scheduler.triggerAsync();
            awaitCondition(() -> !scheduler.isRunning(), Duration.ofSeconds(10));
            flushFxQueue();

            assertEquals(32, scheduler.getLastVisionMicroBatchSize());
            assertEquals(3, scheduler.getVisionBatchesProcessed());
            assertEquals(List.of(32, 32, 6), batchSizes, "GPU 模式必須依 micro-batch = 32 分批（32 + 32 + 6）");
            assertTrue(requestedModes.stream().allMatch(m -> m == HardwareDetector.InferenceMode.GPU),
                    "HardwareDetector 偵測為 GPU 時應以 InferenceMode.GPU 呼叫 SigLIPInference");
            assertFalse(gpuState.isWarningCpuPending());
            assertFalse(gpuState.hasCpuWarningBeenShownThisSession(), "GPU 模式絕不可觸發 CPU 降級警告");
            assertEquals(70L, basicInfoRepo.countByStatus(ImageStatus.DONE));
            assertNotNull(tagDefRepo.findAllTextVectors().get(tag.getTagId()));
        }
    }

    @Test
    void gpuRuntimeFailure_automaticallyDowngradesToCpuMicroBatch4_triggersCpuWarningOnce_andCompletesTagging()
            throws Exception {
        TagInfo tag = tagDefRepo.insertTag("少女", true).orElseThrow();
        Path imgDir = Files.createDirectories(tempDir.resolve("gpu_fallback_imgs"));
        for (int i = 1; i <= 6; i++) {
            Path p = TestImageFixtures.writePng(imgDir.resolve("fb_" + i + ".png"), 24, 24, new Color(120, i * 25, 90));
            basicInfoRepo.insertIgnore(new ImageInfo(
                    "gpu-fb-hash-" + i,
                    p.toString(),
                    LocalDateTime.of(2026, 7, 3, 10, i),
                    24,
                    24,
                    ImageStatus.NOT_YET));
        }

        AIStatusState fallbackState = new AIStatusState();
        AtomicInteger cpuWarningCount = new AtomicInteger(0);
        runOnFxAndWait(() -> {
            fallbackState.warningCpuPendingProperty().addListener((obs, oldVal, newVal) -> {
                if (Boolean.TRUE.equals(newVal)) {
                    cpuWarningCount.incrementAndGet();
                    fallbackState.acknowledgeCpuWarning();
                }
            });
            return null;
        });

        List<Integer> observedCpuBatchSizes = Collections.synchronizedList(new ArrayList<>());
        try (SigLIPInference failingGpuInference = new SigLIPInference(visionModelPath, textModelPath, tokenizerPath) {
            @Override
            public synchronized void loadTextSession(HardwareDetector.InferenceMode mode)
                    throws OrtException, IOException {
                if (mode == HardwareDetector.InferenceMode.GPU) {
                    throw new OrtException(OrtException.OrtErrorCode.ORT_EP_FAIL, "Simulated DirectML device out of memory");
                }
                super.loadTextSession(mode);
            }

            @Override
            public synchronized List<float[]> inferImageEmbeddingsFromPreprocessed(List<float[]> preprocessedImages)
                    throws OrtException {
                observedCpuBatchSizes.add(preprocessedImages.size());
                return super.inferImageEmbeddingsFromPreprocessed(preprocessedImages);
            }
        }) {
            AITaskSchedulerImpl scheduler = new AITaskSchedulerImpl(
                    tagDefRepo,
                    basicInfoRepo,
                    imageTagRepo,
                    embeddingRepo,
                    new StubHardwareDetector(HardwareDetector.DetectionResult.gpu()),
                    failingGpuInference,
                    new GetTagBoolean(),
                    fallbackState);

            scheduler.triggerAsync();
            awaitCondition(() -> !scheduler.isRunning(), Duration.ofSeconds(10));
            flushFxQueue();
            awaitCondition(() -> fallbackState.getStatus() == SystemStatus.STAY, Duration.ofSeconds(5));
            flushFxQueue();

            assertEquals(4, scheduler.getLastVisionMicroBatchSize(), "GPU 載入失敗後應自動切換為 CPU micro-batch = 4");
            assertEquals(List.of(4, 2), observedCpuBatchSizes, "6 張圖片於降級 CPU 後應拆為 4 + 2 兩批完成");
            assertEquals(1, cpuWarningCount.get(), "GPU 執行期降級 CPU 時應觸發單次 WarningCPU");
            assertTrue(fallbackState.hasCpuWarningBeenShownThisSession());
            assertEquals(6L, basicInfoRepo.countByStatus(ImageStatus.DONE));
            assertNotNull(tagDefRepo.findAllTextVectors().get(tag.getTagId()));
            assertFalse(failingGpuInference.isLoaded());
        }
    }

    // ------------------------------------------------------------------ 2. 階段二損毀圖檔移除 + 階段三 256 批次與缺向量降級回 not yet

    @Test
    void phase2CorruptedFileRemoval_andPhase3Batch256WithMissingEmbeddingDowngradeToNotYet() throws Exception {
        TagInfo tagGirl = tagDefRepo.insertTag("少女", true).orElseThrow();
        TagInfo tagBeach = tagDefRepo.insertTag("海灘", true).orElseThrow();

        Path validDir = Files.createDirectories(tempDir.resolve("mixed_imgs"));
        Path validPng = TestImageFixtures.writePng(validDir.resolve("valid_1.png"), 40, 40, Color.MAGENTA);
        Path validWebp = TestImageFixtures.writeDecodableWebp(validDir.resolve("valid_2.webp"), 40, 40, Color.CYAN);

        // 三種損毀／無效檔案情境：0 byte 空檔、亂碼壞圖、磁碟不存在路徑
        Path zeroByteFile = Files.write(validDir.resolve("empty_0byte.jpg"), new byte[0]);
        Path garbageJpg = Files.writeString(validDir.resolve("corrupted.jpeg"), "NOT_A_VALID_JPEG_BINARY_STREAM");
        Path missingFile = validDir.resolve("does_not_exist.jfif");

        basicInfoRepo.insertIgnoreAll(List.of(
                new ImageInfo("hash-valid-png", validPng.toString(), LocalDateTime.of(2026, 8, 1, 10, 0), 40, 40, ImageStatus.NOT_YET),
                new ImageInfo("hash-bad-zero", zeroByteFile.toString(), LocalDateTime.of(2026, 8, 1, 10, 1), 40, 40, ImageStatus.NOT_YET),
                new ImageInfo("hash-bad-corrupt", garbageJpg.toString(), LocalDateTime.of(2026, 8, 1, 10, 2), 40, 40, ImageStatus.NOT_YET),
                new ImageInfo("hash-valid-webp", validWebp.toString(), LocalDateTime.of(2026, 8, 1, 10, 3), 40, 40, ImageStatus.NOT_YET),
                new ImageInfo("hash-bad-missing", missingFile.toString(), LocalDateTime.of(2026, 8, 1, 10, 4), 40, 40, ImageStatus.NOT_YET)));

        HardwareDetector cpuDetector = new StubHardwareDetector(HardwareDetector.DetectionResult.cpu());
        try (SigLIPInference inference = new SigLIPInference(visionModelPath, textModelPath, tokenizerPath)) {
            AITaskSchedulerImpl scheduler = new AITaskSchedulerImpl(
                    tagDefRepo, basicInfoRepo, imageTagRepo, embeddingRepo,
                    cpuDetector, inference, new GetTagBoolean(), statusState);

            scheduler.triggerAsync();
            awaitSchedulerIdleAndStay(scheduler, Duration.ofSeconds(10));

            // 驗證 3 張損毀圖檔已自 BasicInfo 移除，絕不滯留於 not yet 造成無窮迴圈
            assertEquals(3, scheduler.getCorruptedImagesRemovedCount());
            assertTrue(basicInfoRepo.findByImageHash("hash-bad-zero").isEmpty());
            assertTrue(basicInfoRepo.findByImageHash("hash-bad-corrupt").isEmpty());
            assertTrue(basicInfoRepo.findByImageHash("hash-bad-missing").isEmpty());

            // 2 張有效圖片完成推論、快取向量並寫入標籤
            assertEquals(2L, basicInfoRepo.count());
            assertEquals(2L, basicInfoRepo.countByStatus(ImageStatus.DONE));
            assertTrue(embeddingRepo.exists("hash-valid-png"));
            assertTrue(embeddingRepo.exists("hash-valid-webp"));
            assertEquals(2, imageTagRepo.findByImageHash("hash-valid-png").size());

            // 建立額外 298 張已完成快取之圖片（合計 300 張），測試階段三固定批次 256（256 + 44）與缺快取向量降級回 not yet
            float[] sampleCachedVec = embeddingRepo.findByImageHash("hash-valid-png").orElseThrow();
            List<ImageInfo> bulkImages = new ArrayList<>(298);
            Map<String, float[]> bulkVectors = new java.util.LinkedHashMap<>();
            List<ImageTagMatch> bulkInitialTags = new ArrayList<>();
            for (int i = 1; i <= 298; i++) {
                String h = String.format("hash-cached-%03d", i);
                Path p = (i <= 2)
                        ? TestImageFixtures.writeJpeg(validDir.resolve("reextract_" + i + ".jpg"), 32, 32, Color.GREEN)
                        : validDir.resolve("cached_virtual_" + i + ".png");
                bulkImages.add(new ImageInfo(h, p.toString(), LocalDateTime.of(2026, 8, 2, 10, 0), 32, 32, ImageStatus.DONE));
                // 刻意讓前 2 張（hash-cached-001, hash-cached-002）缺少 ImageEmbedding 快取向量！
                if (i > 2) {
                    bulkVectors.put(h, sampleCachedVec);
                }
                bulkInitialTags.add(new ImageTagMatch(h, tagGirl.getTagId(), true));
                bulkInitialTags.add(new ImageTagMatch(h, tagBeach.getTagId(), false));
            }
            basicInfoRepo.insertIgnoreAll(bulkImages);
            embeddingRepo.upsertAll(bulkVectors);
            imageTagRepo.upsertBackgroundBatch(bulkInitialTags);

            // 新增第 3 個全域標籤 -> 300 張 done 全數轉為 need update
            TagInfo tagSunset = tagUpdate.addGlobalTag("sunset").orElseThrow();
            assertEquals(300L, basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE));

            int visionBatchesBefore = scheduler.getVisionBatchesProcessed();
            scheduler.triggerAsync();
            awaitSchedulerIdleAndStay(scheduler, Duration.ofSeconds(10));

            // 驗證：
            // - 300 張 need update 分 2 批（256 + 44）處理
            // - 缺少快取向量之 2 張（hash-cached-001/002）自動降級回 not yet，並於下一輪階段二重跑 Vision Encoder 補齊快取向量
            // - 其餘 298 張完全跳過 Vision Encoder，直接以快取向量補算新標籤 sunset
            assertEquals(2, scheduler.getDowngradedMissingEmbeddingCount());
            assertEquals(2, scheduler.getNeedUpdateBatchesProcessed(), "300 張 need update 應以固定批次 256 分為 2 批");
            assertEquals(visionBatchesBefore + 1, scheduler.getVisionBatchesProcessed(),
                    "僅有缺快取向量被降級之 2 張圖片重進階段二執行 1 次視覺推論");
            assertTrue(embeddingRepo.exists("hash-cached-001"));
            assertTrue(embeddingRepo.exists("hash-cached-002"));
            assertEquals(300L, basicInfoRepo.countByStatus(ImageStatus.DONE));
            assertEquals(0L, basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE));
            assertEquals(0L, basicInfoRepo.countByStatus(ImageStatus.NOT_YET));
            assertTrue(imageTagRepo.find("hash-cached-250", tagSunset.getTagId()).isPresent());
            assertTrue(imageTagRepo.find("hash-cached-001", tagSunset.getTagId()).isPresent());
        }
    }

    // ------------------------------------------------------------------ 3. WHERE IsManual = 0 防覆寫保護（階段二、階段三與併發改標）

    @Test
    void manualTags_areStrictlyProtectedFromOverwriteAcrossPhase2AndPhase3() throws Exception {
        TagInfo tagPositiveByAi = tagDefRepo.insertTag("少女", true).orElseThrow();
        TagInfo tagNegativeByAi = tagDefRepo.insertTag("夜景", true).orElseThrow();

        Path imgFile = TestImageFixtures.writePng(tempDir.resolve("manual_guard.png"), 32, 32, Color.BLUE);
        String imageHash = "hash-manual-guard-001";
        basicInfoRepo.insertIgnore(new ImageInfo(
                imageHash,
                imgFile.toString(),
                LocalDateTime.of(2026, 9, 1, 9, 0),
                32,
                32,
                ImageStatus.NOT_YET));

        // 模擬使用者於圖片尚在 not yet 排隊期間，先於 Modifier4IMG 手動將「少女」取消（IsMatch=false, IsManual=1）、
        // 並手動勾選「夜景」（IsMatch=true, IsManual=1）
        modifier4IMG.updateManualTag(imageHash, tagPositiveByAi.getTagId(), false);
        modifier4IMG.updateManualTag(imageHash, tagNegativeByAi.getTagId(), true);

        // 自訂 GetTagBoolean 参数使 AI 對所有點積幾乎必判 true（或與手動設定完全相反），嚴格測試 SQL WHERE IsManual = 0 防覆寫
        GetTagBoolean forceMatchAi = GetTagBoolean.withTemperatureScale(1.0, 20.0, 0.5); // sigmoid(~20) ≈ 1.0 -> AI 一律判 true

        try (SigLIPInference inference = new SigLIPInference(visionModelPath, textModelPath, tokenizerPath)) {
            AITaskSchedulerImpl scheduler = new AITaskSchedulerImpl(
                    tagDefRepo,
                    basicInfoRepo,
                    imageTagRepo,
                    embeddingRepo,
                    new StubHardwareDetector(HardwareDetector.DetectionResult.cpu()),
                    inference,
                    forceMatchAi,
                    statusState);

            // 1. 階段二推論：AI 對「少女」判 true，但資料庫已有 IsManual = 1 之 IsMatch = false，絕不可被覆寫！
            scheduler.triggerAsync();
            awaitSchedulerIdleAndStay(scheduler, Duration.ofSeconds(10));

            ImageTagInfo girlAfterPhase2 = imageTagRepo.find(imageHash, tagPositiveByAi.getTagId()).orElseThrow();
            assertFalse(girlAfterPhase2.isMatch(), "階段二寫入必須遵守 WHERE IsManual = 0，不得覆蓋使用者手動取消之標籤");
            assertTrue(girlAfterPhase2.isManual());

            // 2. 新增全域標籤「海灘」，並在階段三執行前先把「海灘」手動設為 false（IsManual = 1），同時新增「泳裝」（未手動設定，由 AI 判 true）
            TagInfo tagBeachManualFalse = tagUpdate.addGlobalTag("海灘").orElseThrow();
            TagInfo tagSwimsuitAiTrue = tagUpdate.addGlobalTag("泳裝").orElseThrow();
            modifier4IMG.updateManualTag(imageHash, tagBeachManualFalse.getTagId(), false);

            scheduler.triggerAsync();
            awaitSchedulerIdleAndStay(scheduler, Duration.ofSeconds(10));

            ImageTagInfo girlAfterPhase3 = imageTagRepo.find(imageHash, tagPositiveByAi.getTagId()).orElseThrow();
            ImageTagInfo nightAfterPhase3 = imageTagRepo.find(imageHash, tagNegativeByAi.getTagId()).orElseThrow();
            ImageTagInfo beachAfterPhase3 = imageTagRepo.find(imageHash, tagBeachManualFalse.getTagId()).orElseThrow();
            ImageTagInfo swimsuitAfterPhase3 = imageTagRepo.find(imageHash, tagSwimsuitAiTrue.getTagId()).orElseThrow();

            assertFalse(girlAfterPhase3.isMatch());
            assertTrue(girlAfterPhase3.isManual());
            assertTrue(nightAfterPhase3.isMatch());
            assertTrue(nightAfterPhase3.isManual());
            assertFalse(beachAfterPhase3.isMatch(), "階段三補算新標籤時若使用者已手動指定 IsManual = 1，亦絕不可覆蓋");
            assertTrue(beachAfterPhase3.isManual());
            assertTrue(swimsuitAfterPhase3.isMatch(), "未手動指定之新標籤應由 AI 正常補寫（IsManual = 0）");
            assertFalse(swimsuitAfterPhase3.isManual());
        }
    }

    // ------------------------------------------------------------------ 4. 防重入原子鎖 + 階段二／階段三併發新增標籤競態閉環

    @Test
    void antiReentryLock_andConcurrentAddGlobalTagDuringPhase2AndPhase3_neverMissesAnyTag() throws Exception {
        tagDefRepo.insertTag("少女", true);
        Path dir = Files.createDirectories(tempDir.resolve("race_imgs"));
        for (int i = 1; i <= 6; i++) {
            Path f = TestImageFixtures.writePng(dir.resolve("r_" + i + ".png"), 32, 32, new Color(30 * i, 100, 200));
            basicInfoRepo.insertIgnore(new ImageInfo(
                    "race-hash-" + i,
                    f.toString(),
                    LocalDateTime.of(2026, 10, 1, 10, i),
                    32,
                    32,
                    ImageStatus.NOT_YET));
        }

        CountDownLatch enteredFirstVisionBatch = new CountDownLatch(1);
        CountDownLatch releaseFirstVisionBatch = new CountDownLatch(1);
        AtomicInteger concurrentActiveWorkers = new AtomicInteger(0);
        AtomicInteger maxObservedWorkers = new AtomicInteger(0);
        AtomicBoolean firstVisionHookFired = new AtomicBoolean(false);

        try (SigLIPInference hookedInference = new SigLIPInference(visionModelPath, textModelPath, tokenizerPath) {
            @Override
            public synchronized List<float[]> inferImageEmbeddingsFromPreprocessed(List<float[]> preprocessedImages)
                    throws OrtException {
                int current = concurrentActiveWorkers.incrementAndGet();
                maxObservedWorkers.accumulateAndGet(current, Math::max);
                try {
                    if (firstVisionHookFired.compareAndSet(false, true)) {
                        enteredFirstVisionBatch.countDown();
                        try {
                            assertTrue(releaseFirstVisionBatch.await(10, TimeUnit.SECONDS));
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return super.inferImageEmbeddingsFromPreprocessed(preprocessedImages);
                } finally {
                    concurrentActiveWorkers.decrementAndGet();
                }
            }
        }) {
            AITaskSchedulerImpl scheduler = new AITaskSchedulerImpl(
                    tagDefRepo,
                    basicInfoRepo,
                    imageTagRepo,
                    embeddingRepo,
                    new StubHardwareDetector(HardwareDetector.DetectionResult.cpu()),
                    hookedInference,
                    new GetTagBoolean(),
                    statusState);

            scheduler.triggerAsync();
            assertTrue(enteredFirstVisionBatch.await(10, TimeUnit.SECONDS), "應進入第一批階段二視覺推論");
            assertTrue(scheduler.isRunning());

            // 1. 排程執行期間多執行緒密集呼叫 triggerAsync() -> 原子鎖必須全數攔截重入
            for (int i = 0; i < 5; i++) {
                scheduler.triggerAsync();
            }
            assertEquals(5, scheduler.getReentryRejectedCount(), "執行中重複觸發必須直接返回且記錄防重入拒絕");

            // 2. 關鍵競態測試（architecture.md 4.3 階段一 [v2 修正]）：
            // 此刻第 1 批（4 張）尚處於 Status = 'not yet' 且已載入舊標籤向量（「少女」）；
            // 前台併發新增全域標籤「海灘」（僅將 done 轉為 need update，不會改動正在算的第 1 批 not yet），
            // 第 1 批算完標為 done 時會暫時缺少「海灘」，必須由返回階段一後之「一致性補標記」自動抓回標為 need update！
            TagInfo concurrentPhase2Tag = tagUpdate.addGlobalTag("海灘").orElseThrow();
            scheduler.triggerAsync(); // 重入再次被擋下

            releaseFirstVisionBatch.countDown();
            awaitSchedulerIdleAndStay(scheduler, Duration.ofSeconds(10));

            assertEquals(1, maxObservedWorkers.get(), "單例原子鎖保證絕無超過 1 個推論執行緒同時運作");
            assertTrue(scheduler.getConsistencyBackfillCount() >= 4,
                    "階段一一致性補標記必須將階段二競態漏算『海灘』之第 1 批 done 圖片補標記為 need update");
            assertEquals(6L, basicInfoRepo.countByStatus(ImageStatus.DONE));
            for (int i = 1; i <= 6; i++) {
                assertTrue(
                        imageTagRepo.find("race-hash-" + i, concurrentPhase2Tag.getTagId()).isPresent(),
                        "所有圖片（含競態下剛完成階段二之第 1 批）皆必須補齊併發新增標籤『海灘』");
            }
        }
    }

    @Test
    void phase3ConcurrentNewTag_jumpsBackToPhase1WithoutNullVectorFailure_andCompletesAllTags() throws Exception {
        TagInfo initialTag = tagDefRepo.insertTag("風景", true).orElseThrow();
        Path img = TestImageFixtures.writePng(tempDir.resolve("p3_race.png"), 32, 32, Color.ORANGE);

        // 建立 260 張已完成快取之圖片（分 256 + 4 兩批進入階段三）
        float[] vec = new float[TEST_EMBED_DIM];
        vec[0] = 1.0f;
        List<ImageInfo> images = new ArrayList<>(260);
        Map<String, float[]> embeddings = new java.util.LinkedHashMap<>();
        List<ImageTagMatch> existingMatches = new ArrayList<>(260);
        for (int i = 1; i <= 260; i++) {
            String hash = String.format("p3-race-%03d", i);
            images.add(new ImageInfo(
                    hash,
                    img.toString() + "#" + i,
                    LocalDateTime.of(2026, 10, 2, 8, 0),
                    32,
                    32,
                    ImageStatus.DONE));
            embeddings.put(hash, vec);
            existingMatches.add(new ImageTagMatch(hash, initialTag.getTagId(), true));
        }
        basicInfoRepo.insertIgnoreAll(images);
        embeddingRepo.upsertAll(embeddings);
        imageTagRepo.upsertBackgroundBatch(existingMatches);
        tagDefRepo.updateTextVector(initialTag.getTagId(), vec);

        // 先新增「室內」使 260 張進入 need update
        TagInfo tagIndoor = tagUpdate.addGlobalTag("室內").orElseThrow();

        AtomicBoolean injectedMidPhase3 = new AtomicBoolean(false);
        AtomicReference<TagInfo> midPhase3TagRef = new AtomicReference<>();

        // 在階段三第 1 批（256 張）進行向量點積期間，模擬前台併發再新增另一個 TextVector = NULL 之標籤「夜景」
        GetTagBoolean raceInjectingMatcher = new GetTagBoolean() {
            @Override
            public Map<Integer, Boolean> matchTags(float[] imageVector, Map<Integer, float[]> textVectorsByTagId) {
                if (injectedMidPhase3.compareAndSet(false, true)) {
                    midPhase3TagRef.set(tagUpdate.addGlobalTag("夜景").orElseThrow());
                }
                return super.matchTags(imageVector, textVectorsByTagId);
            }
        };

        try (SigLIPInference inference = new SigLIPInference(visionModelPath, textModelPath, tokenizerPath)) {
            AITaskSchedulerImpl scheduler = new AITaskSchedulerImpl(
                    tagDefRepo,
                    basicInfoRepo,
                    imageTagRepo,
                    embeddingRepo,
                    new StubHardwareDetector(HardwareDetector.DetectionResult.gpu()),
                    inference,
                    raceInjectingMatcher,
                    statusState);

            scheduler.triggerAsync();
            awaitSchedulerIdleAndStay(scheduler, Duration.ofSeconds(10));

            TagInfo midPhase3Tag = midPhase3TagRef.get();
            assertNotNull(midPhase3Tag);
            assertFalse(tagDefRepo.hasTagsWithoutTextVector(), "階段三跳回階段一後必須先補算『夜景』之 TextVector");
            assertEquals(260L, basicInfoRepo.countByStatus(ImageStatus.DONE));
            assertEquals(0L, basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE));

            // 抽樣驗證第 1 批與第 2 批圖片皆同時擁有「室內」與併發新增之「夜景」標籤紀錄
            for (String sampleHash : List.of("p3-race-001", "p3-race-256", "p3-race-260")) {
                Set<Integer> tagIds = imageTagRepo.findByImageHash(sampleHash).stream()
                        .map(ImageTagInfo::getTagId)
                        .collect(java.util.stream.Collectors.toSet());
                assertTrue(tagIds.contains(tagIndoor.getTagId()));
                assertTrue(tagIds.contains(midPhase3Tag.getTagId()),
                        sampleHash + " 必須透過階段一補算與一致性補標記完成併發新標籤『夜景』");
            }
        }
    }

    // ------------------------------------------------------------------ 5. try-finally 異常容錯保證（釋放 Session、解鎖、復原 stay）

    @Test
    void unexpectedInferenceException_releasesOnnxSessions_unlocksScheduler_restoresStay_andAllowsSubsequentRecovery()
            throws Exception {
        tagDefRepo.insertTag("少女", true);
        Path img = TestImageFixtures.writePng(tempDir.resolve("boom.png"), 32, 32, Color.YELLOW);
        basicInfoRepo.insertIgnore(new ImageInfo(
                "hash-boom-001",
                img.toString(),
                LocalDateTime.of(2026, 11, 1, 12, 0),
                32,
                32,
                ImageStatus.NOT_YET));

        AtomicBoolean failNextTextInference = new AtomicBoolean(true);

        try (SigLIPInference faultInjectableInference = new SigLIPInference(visionModelPath, textModelPath, tokenizerPath) {
            @Override
            public synchronized List<float[]> inferTextEmbeddings(List<String> tagNames) throws OrtException {
                if (failNextTextInference.compareAndSet(true, false)) {
                    throw new OrtException(OrtException.OrtErrorCode.ORT_RUNTIME_EXCEPTION, "Simulated fatal ONNX runtime crash");
                }
                return super.inferTextEmbeddings(tagNames);
            }
        }) {
            AITaskSchedulerImpl scheduler = new AITaskSchedulerImpl(
                    tagDefRepo,
                    basicInfoRepo,
                    imageTagRepo,
                    embeddingRepo,
                    new StubHardwareDetector(HardwareDetector.DetectionResult.cpu()),
                    faultInjectableInference,
                    new GetTagBoolean(),
                    statusState);

            // 第一次觸發：階段一拋出未預期 OrtException
            scheduler.triggerAsync();
            awaitSchedulerIdleAndStay(scheduler, Duration.ofSeconds(10));

            // 驗證 try-finally 三大保證：1. ONNX Session 釋放  2. 原子鎖解除  3. AIStatusState 復原為 stay
            assertFalse(faultInjectableInference.isLoaded(), "發生未預期例外時 finally 必須釋放已載入之 ONNX Session / Tokenizer");
            assertEquals(1, scheduler.getSessionReleaseCount());
            assertFalse(scheduler.isRunning(), "發生未預期例外時 finally 必須解除單例原子鎖");
            assertEquals(SystemStatus.STAY, statusState.getStatus(), "發生未預期例外時 finally 必須將狀態復原為 stay");

            // 第二次觸發：故障排除後可重新取得執行鎖並順利完成所有未完任務
            scheduler.triggerAsync();
            awaitSchedulerIdleAndStay(scheduler, Duration.ofSeconds(10));

            assertEquals(2, scheduler.getSessionReleaseCount());
            assertFalse(faultInjectableInference.isLoaded());
            assertEquals(1L, basicInfoRepo.countByStatus(ImageStatus.DONE));
            assertFalse(tagDefRepo.hasTagsWithoutTextVector());
            assertEquals(SystemStatus.STAY, statusState.getStatus());
        }
    }

    @Test
    void phase4SecondaryConfirmation_andReleaseBoundaryRace_picksUpLateArrivingWorkBeforeReturningStay()
            throws Exception {
        tagDefRepo.insertTag("少女", true);
        Path dir = Files.createDirectories(tempDir.resolve("phase4_imgs"));
        Path firstImg = TestImageFixtures.writePng(dir.resolve("first.png"), 32, 32, Color.BLUE);
        Path latePhase4Img = TestImageFixtures.writePng(dir.resolve("late_phase4.png"), 32, 32, Color.RED);
        Path lateReleaseImg = TestImageFixtures.writePng(dir.resolve("late_release.png"), 32, 32, Color.GREEN);

        basicInfoRepo.insertIgnore(new ImageInfo(
                "hash-p4-first",
                firstImg.toString(),
                LocalDateTime.of(2026, 11, 2, 10, 0),
                32,
                32,
                ImageStatus.NOT_YET));

        AtomicBoolean injectedInPhase4Check = new AtomicBoolean(false);
        AtomicBoolean injectedDuringSessionRelease = new AtomicBoolean(false);
        AtomicReference<TagInfo> lateTagRef = new AtomicReference<>();

        // 1. 在階段四首次呼叫 hasTagsWithoutTextVector() 時注入新標籤與新圖片，驗證階段四二次確認跳回階段一（不提前釋放 Session）
        TagDefRepo phase4InjectingTagRepo = new TagDefRepo(sqliteConnection) {
            @Override
            public boolean hasTagsWithoutTextVector() {
                if (injectedInPhase4Check.compareAndSet(false, true)) {
                    basicInfoRepo.insertIgnore(new ImageInfo(
                            "hash-p4-late",
                            latePhase4Img.toString(),
                            LocalDateTime.of(2026, 11, 2, 10, 5),
                            32,
                            32,
                            ImageStatus.NOT_YET));
                    lateTagRef.set(tagUpdate.addGlobalTag("海灘").orElseThrow());
                }
                return super.hasTagsWithoutTextVector();
            }
        };

        // 2. 在 finally 釋放 ONNX Session 瞬間（running 鎖尚未釋放時）再模擬新圖片寫入，驗證解鎖後極窄競態自動接手
        try (SigLIPInference releaseHookedInference = new SigLIPInference(visionModelPath, textModelPath, tokenizerPath) {
            @Override
            public synchronized void releaseSessions() {
                super.releaseSessions();
                if (injectedDuringSessionRelease.compareAndSet(false, true)) {
                    basicInfoRepo.insertIgnore(new ImageInfo(
                            "hash-release-race",
                            lateReleaseImg.toString(),
                            LocalDateTime.of(2026, 11, 2, 10, 10),
                            32,
                            32,
                            ImageStatus.NOT_YET));
                }
            }
        }) {
            AITaskSchedulerImpl scheduler = new AITaskSchedulerImpl(
                    phase4InjectingTagRepo,
                    basicInfoRepo,
                    imageTagRepo,
                    embeddingRepo,
                    new StubHardwareDetector(HardwareDetector.DetectionResult.cpu()),
                    releaseHookedInference,
                    new GetTagBoolean(),
                    statusState);

            scheduler.triggerAsync();
            awaitSchedulerIdleAndStay(scheduler, Duration.ofSeconds(10));

            TagInfo lateTag = lateTagRef.get();
            assertNotNull(lateTag);
            assertEquals(3L, basicInfoRepo.countByStatus(ImageStatus.DONE));
            assertEquals(0L, basicInfoRepo.countByStatus(ImageStatus.NOT_YET));
            assertEquals(0L, basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE));
            assertTrue(imageTagRepo.find("hash-p4-first", lateTag.getTagId()).isPresent());
            assertTrue(imageTagRepo.find("hash-p4-late", lateTag.getTagId()).isPresent());
            assertTrue(imageTagRepo.find("hash-release-race", lateTag.getTagId()).isPresent());
            assertFalse(releaseHookedInference.isLoaded());
            assertEquals(SystemStatus.STAY, statusState.getStatus());
        }
    }

    @Test
    void schedulerStrictlyRespectsStage4_2ArchitectureBoundaries() {
        assertTrue(com.hashloom.service.AITaskScheduler.class.isInterface());
        assertTrue(com.hashloom.service.AITaskScheduler.class.isAssignableFrom(AITaskSchedulerImpl.class));

        for (java.lang.reflect.Field field : AITaskSchedulerImpl.class.getDeclaredFields()) {
            String typeName = field.getType().getName();
            assertFalse(typeName.startsWith("com.hashloom.ui."),
                    "AITaskSchedulerImpl 不可直接依賴 UI Controller：" + typeName);
            assertFalse(typeName.startsWith("com.hashloom.service.mock."),
                    "AITaskSchedulerImpl 不可依賴 Mock 類別：" + typeName);
            assertFalse(typeName.equals("com.hashloom.repository.ConfigManager"),
                    "AITaskSchedulerImpl 不可讀寫 ConfigManager：" + typeName);
        }
    }

    // ------------------------------------------------------------------ Helpers & Test Fixtures

    private void awaitSchedulerIdleAndStay(AITaskSchedulerImpl scheduler, Duration timeout) throws Exception {
        awaitCondition(() -> !scheduler.isRunning(), timeout);
        flushFxQueue();
        awaitCondition(() -> !scheduler.isRunning() && statusState.getStatus() == SystemStatus.STAY, timeout);
        flushFxQueue();
    }

    private static void awaitCondition(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        assertTrue(condition.getAsBoolean(), "等待排程非同步條件逾時（超過 " + timeout.toMillis() + " ms）");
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

    private static final class StubHardwareDetector extends HardwareDetector {
        private final DetectionResult fixedResult;

        private StubHardwareDetector(DetectionResult fixedResult) {
            super(-1);
            this.fixedResult = fixedResult;
        }

        @Override
        public DetectionResult detect() {
            return fixedResult;
        }
    }

    private static final class ObservingSigLIPInference extends SigLIPInference {
        private final List<Integer> recordedBatchSizes;

        private ObservingSigLIPInference(
                Path visionModelPath,
                Path textModelPath,
                Path tokenizerPath,
                List<Integer> recordedBatchSizes) {
            super(visionModelPath, textModelPath, tokenizerPath);
            this.recordedBatchSizes = recordedBatchSizes;
        }

        @Override
        public synchronized List<float[]> inferImageEmbeddingsFromPreprocessed(List<float[]> preprocessedImages)
                throws OrtException {
            recordedBatchSizes.add(preprocessedImages.size());
            return super.inferImageEmbeddingsFromPreprocessed(preprocessedImages);
        }
    }

    // ------------------------------------------------------------------ Self-contained minimal ONNX & Tokenizer fixtures

    private static Path writeTestVisionOnnx(Path path, int imageSize, int embedDim) throws IOException {
        Files.createDirectories(path.getParent());
        float[] weights = new float[3 * embedDim];
        for (int c = 0; c < 3; c++) {
            for (int d = 0; d < embedDim; d++) {
                weights[c * embedDim + d] = (d % 3 == c) ? (2.0f + 0.5f * c) : 0.15f * (c + 1);
            }
        }
        byte[] weightTensor = encodeFloatTensor("W_vision", new long[]{3L, embedDim}, weights);
        byte[] gapNode = encodeNode("GlobalAveragePool", "gap", List.of("pixel_values"), List.of("pooled_4d"), List.of());
        byte[] flattenNode = encodeNode("Flatten", "flat", List.of("pooled_4d"), List.of("pooled_2d"), List.of(encodeIntAttr("axis", 1L)));
        byte[] matmulNode = encodeNode("MatMul", "proj", List.of("pooled_2d", "W_vision"), List.of("image_embeds"), List.of());
        byte[] graph = encodeGraph(
                "vision_graph",
                List.of(gapNode, flattenNode, matmulNode),
                List.of(weightTensor),
                List.of(encodeValueInfo("pixel_values", 1, new long[]{-1L, 3L, imageSize, imageSize})),
                List.of(encodeValueInfo("image_embeds", 1, new long[]{-1L, embedDim})));
        Files.write(path, encodeModel(graph));
        return path;
    }

    private static Path writeTestTextOnnx(Path path, int seqLen, int embedDim) throws IOException {
        Files.createDirectories(path.getParent());
        float[] weights = new float[seqLen * embedDim];
        for (int pos = 0; pos < seqLen; pos++) {
            for (int d = 0; d < embedDim; d++) {
                weights[pos * embedDim + d] = ((pos + 1) * 0.15f) * (((d + pos) % 5 == 0) ? 3.0f : 0.4f + 0.1f * d);
            }
        }
        byte[] weightTensor = encodeFloatTensor("W_text", new long[]{seqLen, embedDim}, weights);
        byte[] castNode = encodeNode("Cast", "cast_ids", List.of("input_ids"), List.of("ids_f"), List.of(encodeIntAttr("to", 1L)));
        byte[] matmulNode = encodeNode("MatMul", "text_proj", List.of("ids_f", "W_text"), List.of("text_embeds"), List.of());
        byte[] graph = encodeGraph(
                "text_graph",
                List.of(castNode, matmulNode),
                List.of(weightTensor),
                List.of(encodeValueInfo("input_ids", 7, new long[]{-1L, seqLen})),
                List.of(encodeValueInfo("text_embeds", 1, new long[]{-1L, embedDim})));
        Files.write(path, encodeModel(graph));
        return path;
    }

    private static Path writeTestTokenizerJson(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        String json = """
                {
                  "version": "1.0",
                  "truncation": null,
                  "padding": null,
                  "added_tokens": [
                    { "id": 0, "content": "<pad>", "single_word": false, "lstrip": false, "rstrip": false, "normalized": false, "special": true },
                    { "id": 1, "content": "<eos>", "single_word": false, "lstrip": false, "rstrip": false, "normalized": false, "special": true },
                    { "id": 2, "content": "<unk>", "single_word": false, "lstrip": false, "rstrip": false, "normalized": false, "special": true }
                  ],
                  "normalizer": { "type": "Lowercase" },
                  "pre_tokenizer": { "type": "Whitespace" },
                  "post_processor": {
                    "type": "TemplateProcessing",
                    "single": [
                      { "Sequence": { "id": "A", "type_id": 0 } },
                      { "SpecialToken": { "id": "<eos>", "type_id": 0 } }
                    ],
                    "pair": [
                      { "Sequence": { "id": "A", "type_id": 0 } },
                      { "SpecialToken": { "id": "<eos>", "type_id": 0 } },
                      { "Sequence": { "id": "B", "type_id": 0 } },
                      { "SpecialToken": { "id": "<eos>", "type_id": 0 } }
                    ],
                    "special_tokens": {
                      "<eos>": { "id": "<eos>", "ids": [1], "tokens": ["<eos>"] }
                    }
                  },
                  "decoder": null,
                  "model": {
                    "type": "WordLevel",
                    "vocab": {
                      "<pad>": 0,
                      "<eos>": 1,
                      "<unk>": 2,
                      "少女": 3,
                      "海灘": 4,
                      "泳裝": 5,
                      "風景": 6,
                      "室內": 7,
                      "夜景": 8,
                      "sunset": 9
                    },
                    "unk_token": "<unk>"
                  }
                }
                """;
        Files.writeString(path, json, StandardCharsets.UTF_8);
        return path;
    }

    private static byte[] encodeModel(byte[] graphBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarintField(out, 1, 8L);
        writeStringField(out, 2, "hashloom-scheduler-test");
        writeBytesField(out, 7, graphBytes);
        ByteArrayOutputStream opset = new ByteArrayOutputStream();
        writeStringField(opset, 1, "");
        writeVarintField(opset, 2, 13L);
        writeBytesField(out, 8, opset.toByteArray());
        return out.toByteArray();
    }

    private static byte[] encodeGraph(
            String name,
            List<byte[]> nodes,
            List<byte[]> initializers,
            List<byte[]> inputs,
            List<byte[]> outputs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] node : nodes) {
            writeBytesField(out, 1, node);
        }
        writeStringField(out, 2, name);
        for (byte[] init : initializers) {
            writeBytesField(out, 5, init);
        }
        for (byte[] input : inputs) {
            writeBytesField(out, 11, input);
        }
        for (byte[] output : outputs) {
            writeBytesField(out, 12, output);
        }
        return out.toByteArray();
    }

    private static byte[] encodeNode(
            String opType,
            String name,
            List<String> inputs,
            List<String> outputs,
            List<byte[]> attrs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String in : inputs) {
            writeStringField(out, 1, in);
        }
        for (String output : outputs) {
            writeStringField(out, 2, output);
        }
        writeStringField(out, 3, name);
        writeStringField(out, 4, opType);
        for (byte[] attr : attrs) {
            writeBytesField(out, 5, attr);
        }
        return out.toByteArray();
    }

    private static byte[] encodeIntAttr(String name, long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeStringField(out, 1, name);
        writeVarintField(out, 3, value);
        writeVarintField(out, 20, 2L);
        return out.toByteArray();
    }

    private static byte[] encodeFloatTensor(String name, long[] dims, float[] values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (long dim : dims) {
            writeVarintField(out, 1, dim);
        }
        writeVarintField(out, 2, 1L);
        writeStringField(out, 8, name);
        ByteBuffer raw = ByteBuffer.allocate(values.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        raw.asFloatBuffer().put(values);
        writeBytesField(out, 9, raw.array());
        return out.toByteArray();
    }

    private static byte[] encodeValueInfo(String name, int elemType, long[] dims) {
        ByteArrayOutputStream shapeOut = new ByteArrayOutputStream();
        int dyn = 0;
        for (long dim : dims) {
            ByteArrayOutputStream dimOut = new ByteArrayOutputStream();
            if (dim > 0) {
                writeVarintField(dimOut, 1, dim);
            } else {
                writeStringField(dimOut, 2, dyn++ == 0 ? "batch_size" : "dyn_" + dyn);
            }
            writeBytesField(shapeOut, 1, dimOut.toByteArray());
        }
        ByteArrayOutputStream tensorType = new ByteArrayOutputStream();
        writeVarintField(tensorType, 1, elemType);
        writeBytesField(tensorType, 2, shapeOut.toByteArray());
        ByteArrayOutputStream typeProto = new ByteArrayOutputStream();
        writeBytesField(typeProto, 1, tensorType.toByteArray());
        ByteArrayOutputStream valueInfo = new ByteArrayOutputStream();
        writeStringField(valueInfo, 1, name);
        writeBytesField(valueInfo, 2, typeProto.toByteArray());
        return valueInfo.toByteArray();
    }

    private static void writeVarintField(ByteArrayOutputStream out, int fieldNumber, long value) {
        writeRawVarint(out, ((long) fieldNumber << 3));
        writeRawVarint(out, value);
    }

    private static void writeStringField(ByteArrayOutputStream out, int fieldNumber, String value) {
        writeBytesField(out, fieldNumber, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytesField(ByteArrayOutputStream out, int fieldNumber, byte[] payload) {
        writeRawVarint(out, ((long) fieldNumber << 3) | 2L);
        writeRawVarint(out, payload.length);
        out.write(payload, 0, payload.length);
    }

    private static void writeRawVarint(ByteArrayOutputStream out, long value) {
        long current = value;
        while ((current & ~0x7FL) != 0L) {
            out.write((int) ((current & 0x7FL) | 0x80L));
            current >>>= 7;
        }
        out.write((int) current);
    }
}
