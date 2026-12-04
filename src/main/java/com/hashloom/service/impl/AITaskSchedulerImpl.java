package com.hashloom.service.impl;

import ai.onnxruntime.OrtException;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ImageTagInfo;
import com.hashloom.model.TagInfo;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.EmbeddingRepo;
import com.hashloom.repository.ImageTagMatch;
import com.hashloom.repository.ImageTagRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.AITaskScheduler;
import com.hashloom.service.GetTagBoolean;
import com.hashloom.service.HardwareDetector;
import com.hashloom.service.HardwareDetector.DetectionResult;
import com.hashloom.service.HardwareDetector.InferenceMode;
import com.hashloom.service.SigLIPInference;
import com.hashloom.state.AIStatusState;
import javafx.application.Platform;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 背景 AI 算圖單例排程核心正式實作（階段 4-2，取代 MockAITaskScheduler）。
 *
 * <p>嚴格對齊 architecture.md 1.2、2.1～2.4、4.0、4.2、4.3 與 PRD.md 規範：
 * <ul>
 *   <li>[入口 B] 單例防重入原子鎖（{@link AtomicBoolean#compareAndSet(boolean, boolean)}），執行中重入直接返回。</li>
 *   <li>呼叫 {@link HardwareDetector#detect()} 決定 GPU（{@code micro-batch = 32}）或 CPU（{@code micro-batch = 4}），
 *       CPU 降級時確保單次軟體啟動期間僅設定一次 {@code warningCpuPending = true}。</li>
 *   <li>四階段閉環迴圈：
 *     <ol>
 *       <li>階段一：計算 {@code TextVector IS NULL} 全域標籤文字向量回寫 {@link TagDefRepo}，
 *           並執行一致性補標記將缺漏任一標籤紀錄之 {@code done} 圖片標記為 {@code need update}。</li>
 *       <li>階段二：依視覺 {@code micro-batch} 處理 {@code not yet} 圖片，逐圖解碼過濾並自 {@link BasicInfoRepo}
 *           移除損毀圖片防止死迴圈，批次視覺推論寫入 {@link EmbeddingRepo}，計算標籤布林並以
 *           {@code WHERE IsManual = 0} 寫入 {@link ImageTagRepo}，完成後返回階段一。</li>
 *       <li>階段三：以固定批次 {@code 256} 讀取 {@link EmbeddingRepo} 快取向量（跳過 Vision Encoder）處理
 *           {@code need update} 圖片；缺少快取向量者降級回 {@code not yet}，其餘僅補算尚無紀錄之新標籤並保留
 *           既有與 {@code IsManual = 1} 標記，完成後返回階段一。</li>
 *       <li>階段四：佇列清空二次確認；若有新任務寫入則跳回階段一，否則結束迴圈。</li>
 *     </ol>
 *   </li>
 *   <li>跨執行緒安全與資源保證：所有 {@link AIStatusState} 更新一律透過 {@link Platform#runLater} 派發，
 *       外層以 {@code try-finally} 保證釋放 ONNX Session 記憶體、解除原子鎖並復原為 {@code stay}。</li>
 * </ul>
 */
public class AITaskSchedulerImpl implements AITaskScheduler {

    public static final int GPU_VISION_MICRO_BATCH = HardwareDetector.GPU_VISION_MICRO_BATCH;
    public static final int CPU_VISION_MICRO_BATCH = HardwareDetector.CPU_VISION_MICRO_BATCH;
    public static final int NEED_UPDATE_BATCH_SIZE = 256;

    private static final System.Logger LOGGER = System.getLogger(AITaskSchedulerImpl.class.getName());
    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger(1);

    private final TagDefRepo tagDefRepo;
    private final BasicInfoRepo basicInfoRepo;
    private final ImageTagRepo imageTagRepo;
    private final EmbeddingRepo embeddingRepo;
    private final HardwareDetector hardwareDetector;
    private final SigLIPInference sigLipInference;
    private final GetTagBoolean getTagBoolean;
    private final AIStatusState statusState;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object fxFallbackLock = new Object();

    // 排程執行期診斷計數（僅暴露於正式實作供單元與整合測試觀測，不污染 AITaskScheduler 介面）
    private final AtomicInteger lastVisionMicroBatchSize = new AtomicInteger(0);
    private final AtomicInteger visionBatchesProcessed = new AtomicInteger(0);
    private final AtomicInteger needUpdateBatchesProcessed = new AtomicInteger(0);
    private final AtomicInteger textVectorsComputedCount = new AtomicInteger(0);
    private final AtomicInteger sessionReleaseCount = new AtomicInteger(0);
    private final AtomicInteger reentryRejectedCount = new AtomicInteger(0);
    private final AtomicInteger corruptedImagesRemovedCount = new AtomicInteger(0);
    private final AtomicInteger downgradedMissingEmbeddingCount = new AtomicInteger(0);
    private final AtomicInteger consistencyBackfillCount = new AtomicInteger(0);

    public AITaskSchedulerImpl(SQLiteConnection sqliteConnection, AIStatusState statusState) {
        this(
                sqliteConnection,
                new HardwareDetector(),
                new SigLIPInference(),
                new GetTagBoolean(),
                statusState);
    }

    public AITaskSchedulerImpl(
            SQLiteConnection sqliteConnection,
            HardwareDetector hardwareDetector,
            SigLIPInference sigLipInference,
            GetTagBoolean getTagBoolean,
            AIStatusState statusState) {
        this(
                new TagDefRepo(Objects.requireNonNull(sqliteConnection, "sqliteConnection must not be null")),
                new BasicInfoRepo(sqliteConnection),
                new ImageTagRepo(sqliteConnection),
                new EmbeddingRepo(sqliteConnection),
                hardwareDetector,
                sigLipInference,
                getTagBoolean,
                statusState);
    }

    public AITaskSchedulerImpl(
            BasicInfoRepo basicInfoRepo,
            TagDefRepo tagDefRepo,
            ImageTagRepo imageTagRepo,
            EmbeddingRepo embeddingRepo,
            HardwareDetector hardwareDetector,
            SigLIPInference sigLipInference,
            GetTagBoolean getTagBoolean,
            AIStatusState statusState) {
        this(
                tagDefRepo,
                basicInfoRepo,
                imageTagRepo,
                embeddingRepo,
                hardwareDetector,
                sigLipInference,
                getTagBoolean,
                statusState);
    }

    public AITaskSchedulerImpl(
            TagDefRepo tagDefRepo,
            BasicInfoRepo basicInfoRepo,
            ImageTagRepo imageTagRepo,
            EmbeddingRepo embeddingRepo,
            HardwareDetector hardwareDetector,
            SigLIPInference sigLipInference,
            GetTagBoolean getTagBoolean,
            AIStatusState statusState) {
        this.tagDefRepo = Objects.requireNonNull(tagDefRepo, "tagDefRepo must not be null");
        this.basicInfoRepo = Objects.requireNonNull(basicInfoRepo, "basicInfoRepo must not be null");
        this.imageTagRepo = Objects.requireNonNull(imageTagRepo, "imageTagRepo must not be null");
        this.embeddingRepo = Objects.requireNonNull(embeddingRepo, "embeddingRepo must not be null");
        this.hardwareDetector = Objects.requireNonNull(hardwareDetector, "hardwareDetector must not be null");
        this.sigLipInference = Objects.requireNonNull(sigLipInference, "sigLipInference must not be null");
        this.getTagBoolean = Objects.requireNonNull(getTagBoolean, "getTagBoolean must not be null");
        this.statusState = Objects.requireNonNull(statusState, "statusState must not be null");
    }

    @Override
    public void triggerAsync() {
        // 4.2 步驟 2：單例防重入原子鎖檢查；若已在執行中則直接返回
        if (!running.compareAndSet(false, true)) {
            reentryRejectedCount.incrementAndGet();
            return;
        }
        Thread worker = new Thread(
                this::runSchedulerLoop,
                "hashloom-ai-scheduler-" + THREAD_SEQUENCE.getAndIncrement());
        worker.setDaemon(true);
        worker.start();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public AIStatusState getStatusState() {
        return statusState;
    }

    // ------------------------------------------------------------------ Diagnostic getters

    public int getLastVisionMicroBatchSize() {
        return lastVisionMicroBatchSize.get();
    }

    public int getVisionBatchesProcessed() {
        return visionBatchesProcessed.get();
    }

    public int getNeedUpdateBatchesProcessed() {
        return needUpdateBatchesProcessed.get();
    }

    public int getTextVectorsComputedCount() {
        return textVectorsComputedCount.get();
    }

    public int getSessionReleaseCount() {
        return sessionReleaseCount.get();
    }

    public int getReentryRejectedCount() {
        return reentryRejectedCount.get();
    }

    public int getCorruptedImagesRemovedCount() {
        return corruptedImagesRemovedCount.get();
    }

    public int getDowngradedMissingEmbeddingCount() {
        return downgradedMissingEmbeddingCount.get();
    }

    public int getConsistencyBackfillCount() {
        return consistencyBackfillCount.get();
    }

    // ------------------------------------------------------------------ Core scheduler loop (4.2 & 4.3)

    private void runSchedulerLoop() {
        while (true) {
            boolean completedNormally = false;
            try {
                executeSingleCycle();
                completedNormally = true;
            } catch (Throwable ex) {
                LOGGER.log(System.Logger.Level.ERROR, "Unexpected failure in background AI task scheduler", ex);
            } finally {
                // 4.0 總則 2 與 4.3 階段四：於持有執行鎖期間先釋放 ONNX Session 記憶體，再解除原子鎖並確保復原 stay
                try {
                    sigLipInference.releaseSessions();
                    sessionReleaseCount.incrementAndGet();
                } finally {
                    running.set(false);
                    if (!completedNormally) {
                        dispatchToFx(statusState::setStay);
                    }
                }
            }

            if (!completedNormally) {
                return;
            }

            // 消除階段四二次確認結束至 running.set(false) 之間極窄競態：若恰好有新任務寫入則重新取鎖接續處理
            if (safeHasPendingTasks() && running.compareAndSet(false, true)) {
                continue;
            }

            if (!running.get()) {
                dispatchToFx(statusState::setStay);
            }
            return;
        }
    }

    private void executeSingleCycle() throws OrtException, IOException {
        // 4.2 步驟 3～4：硬體偵測並決定視覺推論模式（GPU: micro-batch = 32 / CPU: micro-batch = 4）
        DetectionResult detection = Objects.requireNonNull(
                hardwareDetector.detect(),
                "HardwareDetector.detect() must not return null");
        InferenceMode mode = detection.mode();
        int visionMicroBatch = mode == InferenceMode.GPU ? GPU_VISION_MICRO_BATCH : CPU_VISION_MICRO_BATCH;
        lastVisionMicroBatchSize.set(visionMicroBatch);

        // 4.2 步驟 5：CPU 降級單次啟動警告防呆（記錄本次啟動已提示，並由 AIStatusState 透過 Platform.runLater 設定 warningCpuPending = true）
        if (detection.isCpuFallback()) {
            statusState.requestCpuWarningOnce();
        }

        // 4.2 步驟 6：透過 Platform.runLater 進入 loading 狀態
        int initialPending = countPendingImages();
        dispatchToFx(() -> statusState.setLoading(initialPending));

        long processedImages = 0L;

        // 4.3 核心推論四階段閉環
        while (true) {
            try {
                // ==================== 階段一：缺漏全域標籤文字向量計算與一致性補標記 ====================
                runPhase1MissingTextVectorsAndBackfill(mode);

                // ==================== 階段二：新圖片視覺特徵提取與標籤比對（Status = not yet） ====================
                List<ImageInfo> notYetBatch = basicInfoRepo.findByStatus(ImageStatus.NOT_YET, visionMicroBatch);
                if (!notYetBatch.isEmpty()) {
                    int completedInBatch = processPhase2NotYetBatch(notYetBatch, mode);
                    processedImages += completedInBatch;
                    publishProgress(processedImages);
                    continue; // 返回階段一，確保執行期間若前台新增標籤可優先補算文字向量
                }
            } catch (OrtException | LinkageError gpuEx) {
                if (mode == InferenceMode.GPU) {
                    LOGGER.log(
                            System.Logger.Level.WARNING,
                            "DirectML GPU session load or inference failed ({0}), downgrading to CPU mode (micro-batch = 4)",
                            gpuEx.getMessage());
                    sigLipInference.releaseSessions();
                    mode = InferenceMode.CPU;
                    visionMicroBatch = CPU_VISION_MICRO_BATCH;
                    lastVisionMicroBatchSize.set(visionMicroBatch);
                    statusState.requestCpuWarningOnce();
                    continue;
                }
                throw gpuEx;
            }

            // ==================== 階段三：既有圖片快取向量標籤補算（Status = need update，固定批次 256） ====================
            List<ImageInfo> needUpdateBatch =
                    basicInfoRepo.findByStatus(ImageStatus.NEED_UPDATE, NEED_UPDATE_BATCH_SIZE);
            if (!needUpdateBatch.isEmpty()) {
                int completedInBatch = processPhase3NeedUpdateBatch(needUpdateBatch);
                processedImages += completedInBatch;
                publishProgress(processedImages);
                continue; // [v2 修正] 返回階段一，避免併發新增標籤造成 TextVector == NULL 或漏算
            }

            // ==================== 階段四：佇列清空二次確認 ====================
            if (hasPendingTasks()) {
                continue; // 執行期間有新任務寫入，返回階段一接續處理
            }
            break;
        }
    }

    /**
     * 階段一：計算 {@code TextVector IS NULL} 之全域標籤文字向量回寫 {@link TagDefRepo}，
     * 並執行一致性補標記，將 {@code Status = 'done'} 但缺漏任一全域標籤紀錄之圖片轉為 {@code need update}。
     */
    private void runPhase1MissingTextVectorsAndBackfill(InferenceMode mode) throws OrtException, IOException {
        List<TagInfo> missingTags = tagDefRepo.findWithoutTextVector();
        if (missingTags.isEmpty()) {
            return;
        }

        sigLipInference.loadTextSession(mode);

        // Rule.md 第 5 條：直接將標籤原始字串送入 Tokenizer，不加額外 Prompt 模板
        List<String> rawTagNames = new ArrayList<>(missingTags.size());
        for (TagInfo tag : missingTags) {
            rawTagNames.add(tag.getTagName());
        }

        List<float[]> computedVectors = sigLipInference.inferTextEmbeddings(rawTagNames);
        if (computedVectors.size() != missingTags.size()) {
            throw new IllegalStateException(
                    "Text embedding count mismatch: expected " + missingTags.size()
                            + ", got " + computedVectors.size());
        }

        for (int index = 0; index < missingTags.size(); index++) {
            TagInfo tag = missingTags.get(index);
            if (tagDefRepo.updateTextVector(tag.getTagId(), computedVectors.get(index))) {
                textVectorsComputedCount.incrementAndGet();
            }
        }

        // [v2 修正：消除併發漏算競態] 將所有 Status = 'done' 但於 ImageTag 缺漏任一 TagDef 標籤之圖片標為 need update
        backfillIncompleteDoneImages();
    }

    private void backfillIncompleteDoneImages() {
        List<TagInfo> allTags = tagDefRepo.findAll();
        if (allTags.isEmpty()) {
            return;
        }

        Set<Integer> requiredTagIds = new HashSet<>(allTags.size() * 2);
        for (TagInfo tag : allTags) {
            requiredTagIds.add(tag.getTagId());
        }

        List<ImageInfo> doneImages = basicInfoRepo.findByStatus(ImageStatus.DONE);
        if (doneImages.isEmpty()) {
            return;
        }

        List<String> incompleteHashes = new ArrayList<>();
        for (ImageInfo doneImage : doneImages) {
            List<ImageTagInfo> assignedTags = imageTagRepo.findByImageHash(doneImage.getImageHash());
            if (!coversAllTagIds(assignedTags, requiredTagIds)) {
                incompleteHashes.add(doneImage.getImageHash());
            }
        }

        if (!incompleteHashes.isEmpty()) {
            int updated = basicInfoRepo.updateStatusAll(incompleteHashes, ImageStatus.NEED_UPDATE);
            if (updated > 0) {
                consistencyBackfillCount.addAndGet(updated);
            }
        }
    }

    private static boolean coversAllTagIds(List<ImageTagInfo> assignedTags, Set<Integer> requiredTagIds) {
        if (assignedTags.size() < requiredTagIds.size()) {
            return false;
        }
        Set<Integer> presentIds = new HashSet<>(assignedTags.size() * 2);
        for (ImageTagInfo info : assignedTags) {
            presentIds.add(info.getTagId());
        }
        return presentIds.containsAll(requiredTagIds);
    }

    /**
     * 階段二：處理單批 {@code Status = 'not yet'} 圖片。
     *
     * @return 本批實際完成並更新為 {@code done} 之有效圖片張數
     */
    private int processPhase2NotYetBatch(List<ImageInfo> notYetBatch, InferenceMode mode)
            throws OrtException, IOException {
        Map<Integer, float[]> computedTextVectors = tagDefRepo.findAllTextVectors();

        // 先確保 Vision Session 載入，使 preprocessImage 對齊模型實際輸入尺寸與張量排列（NCHW / NHWC）
        sigLipInference.loadVisionSession(mode);

        List<ImageInfo> validImages = new ArrayList<>(notYetBatch.size());
        List<float[]> preprocessedBatch = new ArrayList<>(notYetBatch.size());

        for (ImageInfo image : notYetBatch) {
            try {
                Path imagePath = Paths.get(image.getFilePath());
                float[] tensor = sigLipInference.preprocessImage(imagePath);
                validImages.add(image);
                preprocessedBatch.add(tensor);
            } catch (IOException | RuntimeException decodeEx) {
                // [v2 修正：單圖損毀防死迴圈] 捕獲單圖解碼／讀取例外並自 BasicInfo 移除無效紀錄
                LOGGER.log(
                        System.Logger.Level.WARNING,
                        "Removing corrupted or unreadable image from BasicInfo: {0} ({1})",
                        image.getFilePath(),
                        decodeEx.getMessage());
                basicInfoRepo.deleteByImageHash(image.getImageHash());
                corruptedImagesRemovedCount.incrementAndGet();
            }
        }

        visionBatchesProcessed.incrementAndGet();

        if (validImages.isEmpty()) {
            return 0;
        }

        List<float[]> imageEmbeddings = sigLipInference.inferImageEmbeddingsFromPreprocessed(preprocessedBatch);
        if (imageEmbeddings.size() != validImages.size()) {
            throw new IllegalStateException(
                    "Vision embedding count mismatch: expected " + validImages.size()
                            + ", got " + imageEmbeddings.size());
        }

        Map<String, float[]> embeddingsByHash = new LinkedHashMap<>(validImages.size() * 2);
        List<String> validHashes = new ArrayList<>(validImages.size());
        List<ImageTagMatch> tagMatches = new ArrayList<>(validImages.size() * Math.max(1, computedTextVectors.size()));

        for (int index = 0; index < validImages.size(); index++) {
            String imageHash = validImages.get(index).getImageHash();
            float[] imageVector = imageEmbeddings.get(index);
            embeddingsByHash.put(imageHash, imageVector);
            validHashes.add(imageHash);

            if (!computedTextVectors.isEmpty()) {
                Map<Integer, Boolean> matchedByTag = getTagBoolean.matchTags(imageVector, computedTextVectors);
                for (Map.Entry<Integer, Boolean> entry : matchedByTag.entrySet()) {
                    tagMatches.add(new ImageTagMatch(imageHash, entry.getKey(), Boolean.TRUE.equals(entry.getValue())));
                }
            }
        }

        embeddingRepo.upsertAll(embeddingsByHash);
        if (!tagMatches.isEmpty()) {
            // 使用防覆寫 Upsert（WHERE ImageTag.IsManual = 0），保護任何使用者手動編輯標籤
            imageTagRepo.upsertBackgroundBatch(tagMatches);
        }
        basicInfoRepo.updateStatusAll(validHashes, ImageStatus.DONE);

        return validHashes.size();
    }

    /**
     * 階段三：以固定批次（256）從 {@link EmbeddingRepo} 讀取快取圖片向量處理 {@code Status = 'need update'} 圖片（跳過 Vision Encoder）。
     *
     * @return 本批實際完成並更新為 {@code done} 之圖片張數
     */
    private int processPhase3NeedUpdateBatch(List<ImageInfo> needUpdateBatch) {
        List<String> batchHashes = new ArrayList<>(needUpdateBatch.size());
        for (ImageInfo image : needUpdateBatch) {
            batchHashes.add(image.getImageHash());
        }

        Map<String, float[]> cachedVectorsByHash = embeddingRepo.findByImageHashes(batchHashes);
        Map<Integer, float[]> computedTextVectors = tagDefRepo.findAllTextVectors();

        List<String> downgradedToNotYetHashes = new ArrayList<>();
        List<String> completedDoneHashes = new ArrayList<>(needUpdateBatch.size());
        List<ImageTagMatch> missingTagMatches = new ArrayList<>();

        for (ImageInfo image : needUpdateBatch) {
            String imageHash = image.getImageHash();
            float[] cachedImageVector = cachedVectorsByHash.get(imageHash);

            // [v2 修正：缺快取向量防死迴圈] 若缺少快取向量則降級回 not yet，交由下一輪階段二重提特徵
            if (cachedImageVector == null || cachedImageVector.length == 0) {
                downgradedToNotYetHashes.add(imageHash);
                downgradedMissingEmbeddingCount.incrementAndGet();
                continue;
            }

            if (!computedTextVectors.isEmpty()) {
                List<ImageTagInfo> existingTags = imageTagRepo.findByImageHash(imageHash);
                Set<Integer> existingTagIds = new HashSet<>(existingTags.size() * 2);
                for (ImageTagInfo existing : existingTags) {
                    existingTagIds.add(existing.getTagId());
                }

                Map<Integer, float[]> missingTagVectors = new LinkedHashMap<>();
                for (Map.Entry<Integer, float[]> entry : computedTextVectors.entrySet()) {
                    if (!existingTagIds.contains(entry.getKey())) {
                        missingTagVectors.put(entry.getKey(), entry.getValue());
                    }
                }

                if (!missingTagVectors.isEmpty()) {
                    Map<Integer, Boolean> evaluated = getTagBoolean.matchTags(cachedImageVector, missingTagVectors);
                    for (Map.Entry<Integer, Boolean> entry : evaluated.entrySet()) {
                        missingTagMatches.add(new ImageTagMatch(
                                imageHash,
                                entry.getKey(),
                                Boolean.TRUE.equals(entry.getValue())));
                    }
                }
            }

            completedDoneHashes.add(imageHash);
        }

        if (!downgradedToNotYetHashes.isEmpty()) {
            basicInfoRepo.updateStatusAll(downgradedToNotYetHashes, ImageStatus.NOT_YET);
        }
        if (!missingTagMatches.isEmpty()) {
            // 僅補寫尚無紀錄之新標籤，並以 WHERE ImageTag.IsManual = 0 防併發手動編輯遭覆寫
            imageTagRepo.upsertBackgroundBatch(missingTagMatches);
        }
        if (!completedDoneHashes.isEmpty()) {
            basicInfoRepo.updateStatusAll(completedDoneHashes, ImageStatus.DONE);
            needUpdateBatchesProcessed.incrementAndGet();
        }

        return completedDoneHashes.size();
    }

    // ------------------------------------------------------------------ Queue & FX dispatch helpers

    boolean hasPendingTasks() {
        return tagDefRepo.hasTagsWithoutTextVector()
                || basicInfoRepo.countByStatus(ImageStatus.NOT_YET) > 0
                || basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE) > 0;
    }

    private boolean safeHasPendingTasks() {
        try {
            return hasPendingTasks();
        } catch (RuntimeException ex) {
            LOGGER.log(System.Logger.Level.WARNING, "Failed to check pending AI tasks after cycle completion", ex);
            return false;
        }
    }

    private int countPendingImages() {
        long pending = basicInfoRepo.countByStatus(ImageStatus.NOT_YET)
                + basicInfoRepo.countByStatus(ImageStatus.NEED_UPDATE);
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, pending));
    }

    private void publishProgress(long processedImages) {
        int safeProcessed = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, processedImages));
        long total = (long) safeProcessed + countPendingImages();
        int safeTotal = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, total));
        dispatchToFx(() -> statusState.updateProgress(safeProcessed, safeTotal));
    }

    /**
     * 嚴格遵循 architecture.md 4.0 總則 1：所有對 {@link AIStatusState} 的狀態更新一律透過 {@link Platform#runLater} 執行。
     */
    void dispatchToFx(Runnable action) {
        Objects.requireNonNull(action, "action must not be null");
        try {
            if (Platform.isFxApplicationThread()) {
                action.run();
            } else {
                Platform.runLater(action);
            }
        } catch (IllegalStateException toolkitNotInitialized) {
            synchronized (fxFallbackLock) {
                action.run();
            }
        }
    }
}
