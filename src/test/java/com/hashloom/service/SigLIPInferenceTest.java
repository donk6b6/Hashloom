package com.hashloom.service;

import ai.onnxruntime.OrtException;
import com.hashloom.service.HardwareDetector.InferenceMode;
import com.hashloom.service.SigLIPInference.ModelPaths;
import com.hashloom.service.SigLIPInference.TokenizedInput;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 SigLIPInference（階段 3-2：依硬體模式載入 Vision / Text ONNX Session、
 * 圖片解碼與前處理、批次視覺推論、DJL HuggingFaceTokenizer 分詞與文字推論、
 * L2 正規化、顯式 Session 記憶體釋放及任務邊界隔離）。
 */
class SigLIPInferenceTest {

    private static final int TEST_IMAGE_SIZE = 32;
    private static final int TEST_SEQ_LEN = 64;
    private static final int TEST_EMBED_DIM = 8;

    @TempDir
    Path tempDir;

    private Path visionModelPath;
    private Path textModelPath;
    private Path tokenizerPath;

    @BeforeEach
    void setUpModelFixtures() throws IOException {
        Path modelDir = tempDir.resolve("models");
        visionModelPath = SigLIPTestFixtures.writeVisionOnnxModel(
                modelDir.resolve("vision_model.onnx"),
                TEST_IMAGE_SIZE,
                TEST_EMBED_DIM,
                "image_embeds",
                false);
        textModelPath = SigLIPTestFixtures.writeTextOnnxModel(
                modelDir.resolve("text_model.onnx"),
                TEST_SEQ_LEN,
                TEST_EMBED_DIM,
                "text_embeds",
                false);
        tokenizerPath = SigLIPTestFixtures.writeHuggingFaceTokenizerJson(
                modelDir.resolve("tokenizer.json"));
    }

    @Test
    void sessionLifecycle_loadsReleasesAndReloadsCleanlyAcrossCpuAndAvailableGpuModes() throws Exception {
        try (SigLIPInference inference = new SigLIPInference(visionModelPath, textModelPath, tokenizerPath)) {
            assertFalse(inference.isLoaded());
            assertFalse(inference.isVisionSessionLoaded());
            assertFalse(inference.isTextSessionLoaded());
            assertFalse(inference.isTokenizerLoaded());
            assertNull(inference.getActiveMode());

            // 未載入 Session 時呼叫推論或分詞應拋出明確 IllegalStateException
            Path samplePng = TestImageFixtures.writePng(tempDir.resolve("unloaded.png"), 16, 16, Color.RED);
            assertThrows(IllegalStateException.class, () -> inference.inferImageEmbedding(samplePng));
            assertThrows(IllegalStateException.class, () -> inference.inferTextEmbedding("少女"));
            assertThrows(IllegalStateException.class, () -> inference.tokenizeTag("少女"));

            // CPU 模式載入
            inference.loadSessions(InferenceMode.CPU);
            assertTrue(inference.isLoaded());
            assertTrue(inference.isVisionSessionLoaded());
            assertTrue(inference.isTextSessionLoaded());
            assertTrue(inference.isTokenizerLoaded());
            assertEquals(InferenceMode.CPU, inference.getActiveMode());
            assertEquals(TEST_IMAGE_SIZE, inference.getTargetImageWidth());
            assertEquals(TEST_IMAGE_SIZE, inference.getTargetImageHeight());
            assertEquals(TEST_SEQ_LEN, inference.getMaxTokenLength());

            float[] cpuImgVec = inference.inferImageEmbedding(samplePng);
            float[] cpuTxtVec = inference.inferTextEmbedding("少女");
            assertUnitL2Norm(cpuImgVec);
            assertUnitL2Norm(cpuTxtVec);

            // 若當前測試機具備可用 DirectML GPU，驗證切換至 GPU 模式推論與 CPU 結果一致
            if (new HardwareDetector().isDirectMlGpuAvailable()) {
                inference.loadSessions(InferenceMode.GPU);
                assertEquals(InferenceMode.GPU, inference.getActiveMode());
                assertTrue(inference.isVisionSessionLoaded());
                assertTrue(inference.isTextSessionLoaded());

                float[] gpuImgVec = inference.inferImageEmbedding(samplePng);
                float[] gpuTxtVec = inference.inferTextEmbedding("少女");
                assertUnitL2Norm(gpuImgVec);
                assertUnitL2Norm(gpuTxtVec);
                assertArrayEquals(cpuImgVec, gpuImgVec, 1e-4f);
                assertArrayEquals(cpuTxtVec, gpuTxtVec, 1e-4f);
            }

            // 顯式釋放 ONNX Session 與 Tokenizer 記憶體（冪等）
            inference.releaseSessions();
            inference.releaseSessions();
            assertFalse(inference.isLoaded());
            assertFalse(inference.isVisionSessionLoaded());
            assertFalse(inference.isTextSessionLoaded());
            assertFalse(inference.isTokenizerLoaded());
            assertNull(inference.getActiveMode());
            assertThrows(IllegalStateException.class, () -> inference.inferImageEmbedding(samplePng));
            assertThrows(IllegalStateException.class, () -> inference.inferTextEmbedding("少女"));

            // 釋放後同一實例必須支援再次載入並正常推論（模擬佇列回到 stay 後使用者再次匯入或新增標籤）
            inference.loadSessions(InferenceMode.CPU);
            assertTrue(inference.isVisionSessionLoaded());
            assertTrue(inference.isTextSessionLoaded());
            assertArrayEquals(cpuImgVec, inference.inferImageEmbedding(samplePng), 1e-6f);
            assertArrayEquals(cpuTxtVec, inference.inferTextEmbedding("少女"), 1e-6f);
        }
    }

    @Test
    void gpuLoadWithInvalidDirectMlDevice_failsCleanlyWithoutLeakingHalfOpenSessions() {
        ModelPaths paths = new ModelPaths(visionModelPath, textModelPath, tokenizerPath);
        try (SigLIPInference inference = new SigLIPInference(paths, 999)) {
            assertThrows(OrtException.class, () -> inference.loadSessions(InferenceMode.GPU));
            assertFalse(inference.isLoaded());
            assertFalse(inference.isVisionSessionLoaded());
            assertFalse(inference.isTextSessionLoaded());
            assertNull(inference.getActiveMode());
        }
    }

    @Test
    void decodeAndPreprocessImage_supportsJpegPngWebpJfifAndNormalizesRgbChannels() throws Exception {
        try (SigLIPInference inference = new SigLIPInference(visionModelPath, textModelPath, tokenizerPath)) {
            inference.loadVisionSession(InferenceMode.CPU);

            Path redPng = TestImageFixtures.writePng(tempDir.resolve("red.png"), 64, 48, new Color(255, 0, 0));
            Path blueJpg = TestImageFixtures.writeJpeg(tempDir.resolve("blue.jpg"), 40, 80, new Color(0, 0, 255));
            Path greenJfif = TestImageFixtures.writeJpeg(tempDir.resolve("green.jfif"), 32, 32, new Color(0, 255, 0));
            Path cyanWebp = TestImageFixtures.writeDecodableWebp(tempDir.resolve("cyan.webp"), 24, 16, new Color(0, 255, 255));

            // 驗證 PNG 純紅像素經 (x/255 - 0.5)/0.5 前處理後為 NCHW: R=+1.0, G=-1.0, B=-1.0
            float[] redPreprocessed = inference.preprocessImage(redPng);
            int plane = TEST_IMAGE_SIZE * TEST_IMAGE_SIZE;
            assertEquals(3 * plane, redPreprocessed.length);
            for (int i = 0; i < plane; i++) {
                assertEquals(1.0f, redPreprocessed[i], 1e-5f);
                assertEquals(-1.0f, redPreprocessed[plane + i], 1e-5f);
                assertEquals(-1.0f, redPreprocessed[2 * plane + i], 1e-5f);
            }

            // 驗證 WEBP 純青色像素 (0, 255, 255) -> R=-1.0, G=+1.0, B=+1.0
            float[] cyanPreprocessed = inference.preprocessImage(cyanWebp);
            assertEquals(3 * plane, cyanPreprocessed.length);
            assertEquals(-1.0f, cyanPreprocessed[0], 1e-5f);
            assertEquals(1.0f, cyanPreprocessed[plane], 1e-5f);
            assertEquals(1.0f, cyanPreprocessed[2 * plane], 1e-5f);

            // 驗證 JPEG 與 JFIF 皆能成功解碼與前處理
            assertEquals(3 * plane, inference.preprocessImage(blueJpg).length);
            assertEquals(3 * plane, inference.preprocessImage(greenJfif).length);

            // 驗證中灰色 BufferedImage (128, 128, 128) 前處理數值
            BufferedImage gray = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
            int rgb128 = new Color(128, 128, 128).getRGB();
            for (int y = 0; y < 10; y++) {
                for (int x = 0; x < 10; x++) {
                    gray.setRGB(x, y, rgb128);
                }
            }
            float[] grayTensor = inference.preprocessImage(gray, 8, 8);
            float expectedGray = ((128.0f / 255.0f) - 0.5f) / 0.5f;
            assertEquals(3 * 64, grayTensor.length);
            assertEquals(expectedGray, grayTensor[0], 1e-5f);
        }
    }

    @Test
    void batchVisionInference_isolatesCorruptedFilesAndOutputsDistinctL2NormalizedEmbeddings() throws Exception {
        // 使用同時含有 3D last_hidden_state 與 2D pooler_output 之 Vision ONNX 模型，驗證輸出節點自動篩選
        Path multiOutVisionPath = SigLIPTestFixtures.writeVisionOnnxModel(
                tempDir.resolve("vision_pooler.onnx"),
                TEST_IMAGE_SIZE,
                TEST_EMBED_DIM,
                "pooler_output",
                true);

        try (SigLIPInference inference = new SigLIPInference(multiOutVisionPath, textModelPath, tokenizerPath)) {
            inference.loadVisionSession(InferenceMode.CPU);

            Path redPng = TestImageFixtures.writePng(tempDir.resolve("b_red.png"), 50, 30, Color.RED);
            Path greenWebp = TestImageFixtures.writeDecodableWebp(tempDir.resolve("b_green.webp"), 32, 32, Color.GREEN);
            Path blueJfif = TestImageFixtures.writeJpeg(tempDir.resolve("b_blue.jfif"), 64, 64, Color.BLUE);
            Path corruptedFile = Files.write(tempDir.resolve("corrupted.jpg"), "NOT_AN_IMAGE".getBytes(StandardCharsets.UTF_8));
            Path emptyFile = Files.createFile(tempDir.resolve("empty.png"));
            Path missingFile = tempDir.resolve("missing.webp");

            // 損毀檔、空檔與不存在路徑於解碼階段拋出 IOException
            assertThrows(IOException.class, () -> inference.preprocessImage(corruptedFile));
            assertThrows(IOException.class, () -> inference.preprocessImage(emptyFile));
            assertThrows(IOException.class, () -> inference.preprocessImage(missingFile));

            // 模擬階段二逐圖解碼過濾壞檔後批次送入 inferImageEmbeddingsFromPreprocessed
            List<Path> mixedCandidates = List.of(redPng, corruptedFile, greenWebp, emptyFile, blueJfif);
            List<float[]> validPreprocessed = new ArrayList<>();
            for (Path candidate : mixedCandidates) {
                try {
                    validPreprocessed.add(inference.preprocessImage(candidate));
                } catch (IOException ignored) {
                    // 略過損毀圖檔
                }
            }
            assertEquals(3, validPreprocessed.size());

            List<float[]> batchEmbeddings = inference.inferImageEmbeddingsFromPreprocessed(validPreprocessed);
            assertEquals(3, batchEmbeddings.size());
            for (float[] vec : batchEmbeddings) {
                assertEquals(TEST_EMBED_DIM, vec.length);
                assertUnitL2Norm(vec);
            }

            // 直接路徑批次推論應與預處理批次結果完全一致，且不同顏色圖片產生相異方向之特徵向量
            List<float[]> directBatchEmbeddings = inference.inferImageEmbeddings(List.of(redPng, greenWebp, blueJfif));
            assertEquals(3, directBatchEmbeddings.size());
            for (int i = 0; i < 3; i++) {
                assertArrayEquals(batchEmbeddings.get(i), directBatchEmbeddings.get(i), 1e-6f);
            }
            assertFalse(Arrays.equals(batchEmbeddings.get(0), batchEmbeddings.get(1)));
            assertFalse(Arrays.equals(batchEmbeddings.get(1), batchEmbeddings.get(2)));
            assertTrue(inference.inferImageEmbeddings(List.of()).isEmpty());
        }
    }

    @Test
    void rawTagTokenizationAndTextInference_passesRawStringDirectlyAndOutputsL2NormalizedVectors() throws Exception {
        // 驗證含 attention_mask 輸入與 pooler_output 輸出之 Text ONNX 模型以及模型目錄建構子
        Path customDir = tempDir.resolve("bundle");
        Files.copy(visionModelPath, customDir.resolve("onnx").resolve("vision_model.onnx")
                .getParent() != null
                ? Files.createDirectories(customDir.resolve("onnx")).resolve("vision_model.onnx")
                : customDir.resolve("vision_model.onnx"));
        SigLIPTestFixtures.writeTextOnnxModel(
                customDir.resolve("onnx").resolve("text_model.onnx"),
                TEST_SEQ_LEN,
                TEST_EMBED_DIM,
                "pooler_output",
                true);
        SigLIPTestFixtures.writeHuggingFaceTokenizerJson(customDir.resolve("tokenizer.json"));

        try (SigLIPInference inference = new SigLIPInference(customDir)) {
            inference.loadTextSession(InferenceMode.CPU);
            assertTrue(inference.isTextSessionLoaded());
            assertTrue(inference.isTokenizerLoaded());
            assertFalse(inference.isVisionSessionLoaded()); // 僅載入 Text Session 時不浪費 Vision 記憶體

            // Rule.md 第 5 條：直接將標籤原始字串送入 Tokenizer，不得包裝 "a photo of ..." 等模板
            // 在 tokenizer.json 中："少女"=4, "<eos>"=1, "<pad>"=0；若被加上 "a photo of " 則首 token 會變成 13 ("a")
            TokenizedInput girlTokenized = inference.tokenizeTag("少女");
            assertEquals(TEST_SEQ_LEN, girlTokenized.sequenceLength());
            long[] ids = girlTokenized.inputIds();
            long[] mask = girlTokenized.attentionMask();
            assertEquals(4L, ids[0], "首個 Token 必須直接為原始標籤『少女』(id=4)，不得夾帶額外 Prompt 前綴");
            assertEquals(1L, ids[1], "第二個 Token 應為 TemplateProcessing 附加之 <eos> (id=1)");
            assertEquals(0L, ids[2], "後續位置應以 <pad> (id=0) 填滿至固定長度 64");
            assertEquals(0L, ids[TEST_SEQ_LEN - 1]);
            assertEquals(1L, mask[0]);
            assertEquals(1L, mask[1]);
            assertEquals(0L, mask[2]);

            // 超長標籤字串截斷時應維持長度 64 並保留結尾 <eos> (id=1)
            String longTag = "girl beach sunset ".repeat(25).strip();
            TokenizedInput truncated = inference.tokenizeTag(longTag);
            assertEquals(TEST_SEQ_LEN, truncated.sequenceLength());
            assertEquals(1L, truncated.inputIds()[TEST_SEQ_LEN - 1]);

            // 拒絕空白或 null 標籤
            assertThrows(IllegalArgumentException.class, () -> inference.tokenizeTag(null));
            assertThrows(IllegalArgumentException.class, () -> inference.tokenizeTag("   "));

            // 批次與單筆文字推論：輸出皆為 L2 正規化 float[]，且單筆與批次結果一致、不同標籤向量可區分
            List<String> tags = List.of("少女", "海灘", "泳裝", "SUNSET");
            List<float[]> batchVectors = inference.inferTextEmbeddings(tags);
            assertEquals(4, batchVectors.size());
            for (int i = 0; i < tags.size(); i++) {
                float[] vec = batchVectors.get(i);
                assertEquals(TEST_EMBED_DIM, vec.length);
                assertUnitL2Norm(vec);
                assertArrayEquals(vec, inference.inferTextEmbedding(tags.get(i)), 1e-6f);
            }
            assertFalse(Arrays.equals(batchVectors.get(0), batchVectors.get(1)));
            assertFalse(Arrays.equals(batchVectors.get(1), batchVectors.get(2)));
            assertTrue(inference.inferTextEmbeddings(List.of()).isEmpty());
        }
    }

    @Test
    void l2Normalize_normalizesStandardVectorsHandlesZeroVectorSafelyAndRejectsInvalidInputs() {
        float[] normalized = SigLIPInference.l2Normalize(new float[]{3.0f, 4.0f});
        assertArrayEquals(new float[]{0.6f, 0.8f}, normalized, 1e-6f);
        assertUnitL2Norm(normalized);

        float[] zero = SigLIPInference.l2Normalize(new float[]{0.0f, 0.0f, 0.0f});
        assertArrayEquals(new float[]{0.0f, 0.0f, 0.0f}, zero, 0.0f);

        assertThrows(NullPointerException.class, () -> SigLIPInference.l2Normalize(null));
        assertThrows(IllegalArgumentException.class, () -> SigLIPInference.l2Normalize(new float[0]));
        assertThrows(IllegalArgumentException.class, () -> SigLIPInference.l2Normalize(new float[]{1.0f, Float.NaN}));
        assertThrows(IllegalArgumentException.class, () -> SigLIPInference.l2Normalize(new float[]{Float.POSITIVE_INFINITY}));
    }

    @Test
    void tokenizerHonorsDoLowerCaseWhenTokenizerJsonHasNoLowercaseNormalizer() throws Exception {
        Path caseDir = Files.createDirectories(tempDir.resolve("case-sensitive-json"));
        String noNormalizerTokenizerJson = Files.readString(tokenizerPath, StandardCharsets.UTF_8)
                .replace("\"normalizer\": {\n    \"type\": \"Lowercase\"\n  },", "\"normalizer\": null,")
                .replace("\"normalizer\": {\r\n    \"type\": \"Lowercase\"\r\n  },", "\"normalizer\": null,");
        Path customTokJson = Files.writeString(caseDir.resolve("tokenizer.json"), noNormalizerTokenizerJson, StandardCharsets.UTF_8);
        Files.writeString(
                caseDir.resolve("tokenizer_config.json"),
                "{ \"do_lower_case\": true, \"pad_token\": \"<pad>\", \"eos_token\": \"<eos>\" }",
                StandardCharsets.UTF_8);

        try (SigLIPInference inference = new SigLIPInference(visionModelPath, textModelPath, customTokJson)) {
            inference.loadTextSession(InferenceMode.CPU);
            TokenizedInput lower = inference.tokenizeTag("sunset");
            TokenizedInput mixed = inference.tokenizeTag("Sunset");
            TokenizedInput upper = inference.tokenizeTag("SUNSET");
            assertEquals(12L, lower.inputIds()[0], "vocab 中 'sunset' 對應 id=12");
            assertArrayEquals(lower.inputIds(), mixed.inputIds(), "do_lower_case=true 時 'Sunset' 應正規化為 'sunset'");
            assertArrayEquals(lower.inputIds(), upper.inputIds(), "do_lower_case=true 時 'SUNSET' 應正規化為 'sunset'");
        }
    }

    @Test
    void bundledFp16Siglip2Models_loadCleanlyOnCpuAndAutoTagMatchingImageWhenPresent() throws Exception {
        ModelPaths bundled = SigLIPInference.resolveDefaultModelPaths();
        Assumptions.assumeTrue(
                Files.isRegularFile(bundled.visionModelPath())
                        && Files.isRegularFile(bundled.textModelPath())
                        && Files.isRegularFile(bundled.tokenizerPath()),
                "Skipping bundled FP16 ONNX verification when external models/ directory is absent");

        BufferedImage beachScene = new BufferedImage(224, 224, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = beachScene.createGraphics();
        try {
            g.setPaint(new java.awt.GradientPaint(0, 0, new Color(70, 160, 245), 0, 110, new Color(180, 225, 255)));
            g.fillRect(0, 0, 224, 110);
            g.setPaint(new java.awt.GradientPaint(0, 110, new Color(0, 105, 180), 0, 165, new Color(40, 185, 205)));
            g.fillRect(0, 110, 224, 55);
            g.setColor(new Color(245, 250, 255));
            g.fillOval(-20, 158, 264, 16);
            g.setPaint(new java.awt.GradientPaint(0, 165, new Color(238, 214, 175), 0, 224, new Color(218, 188, 140)));
            g.fillRect(0, 165, 224, 59);
        } finally {
            g.dispose();
        }
        Path beachFile = tempDir.resolve("bundled_beach_probe.png");
        javax.imageio.ImageIO.write(beachScene, "png", beachFile.toFile());

        try (SigLIPInference inference = new SigLIPInference(bundled, HardwareDetector.DEFAULT_DIRECTML_DEVICE_ID)) {
            // 驗證真實 FP16 ONNX 模型於 CPU 模式可正常載入，不觸發 SimplifiedLayerNormFusion ORT_FAIL
            inference.loadSessions(InferenceMode.CPU);

            assertArrayEquals(
                    inference.tokenizeTag("ui").inputIds(),
                    inference.tokenizeTag("UI").inputIds(),
                    "真實 SigLIP 2 分詞器必須將大寫英文標籤正規化為小寫");

            List<float[]> tagVecs = inference.inferTextEmbeddings(List.of("海灘", "室內", "夜景"));
            float[] imgVec = inference.inferImageEmbedding(beachFile);
            GetTagBoolean matcher = new GetTagBoolean();

            assertTrue(matcher.isMatch(imgVec, tagVecs.get(0)), "海灘場景圖片應自動命中裸標籤『海灘』");
            assertFalse(matcher.isMatch(imgVec, tagVecs.get(1)), "海灘場景圖片不應誤命中無關標籤『室內』");
            assertFalse(matcher.isMatch(imgVec, tagVecs.get(2)), "海灘場景圖片不應誤命中無關標籤『夜景』");
        }
    }

    @Test
    void siglipInferenceStrictlyRespectsStage3_2TaskBoundaries() {
        for (Field field : SigLIPInference.class.getDeclaredFields()) {
            assertCleanBoundaryType(field.getType(), "field " + field.getName());
        }
        for (Constructor<?> constructor : SigLIPInference.class.getDeclaredConstructors()) {
            for (Class<?> paramType : constructor.getParameterTypes()) {
                assertCleanBoundaryType(paramType, "constructor param");
            }
        }
        for (Method method : SigLIPInference.class.getDeclaredMethods()) {
            String methodName = method.getName();
            assertFalse(methodName.toLowerCase().contains("threshold")
                            || methodName.toLowerCase().contains("similarity")
                            || methodName.toLowerCase().contains("tagboolean"),
                    "SigLIPInference 不得越界實作標籤相似度比對與閾值判定：" + methodName);
            assertCleanBoundaryType(method.getReturnType(), "return of " + methodName);
            for (Class<?> paramType : method.getParameterTypes()) {
                assertCleanBoundaryType(paramType, "param of " + methodName);
            }
        }
    }

    private static void assertUnitL2Norm(float[] vector) {
        assertNotNull(vector);
        assertTrue(vector.length > 0);
        double sumSq = 0.0;
        for (float v : vector) {
            assertTrue(Float.isFinite(v), "Vector element must be finite: " + v);
            sumSq += (double) v * (double) v;
        }
        assertEquals(1.0, Math.sqrt(sumSq), 1e-5, "Embedding vector must be L2-normalized to unit length");
    }

    private static void assertCleanBoundaryType(Class<?> type, String context) {
        String name = type.getName();
        assertFalse(name.startsWith("com.hashloom.repository.") || name.startsWith("java.sql."),
                "SigLIPInference 不可讀寫 SQLite 或依賴 Repository（" + context + ": " + name + "）");
        assertFalse(name.startsWith("com.hashloom.state."),
                "SigLIPInference 不可操作 AIStatusState（" + context + ": " + name + "）");
        assertFalse(name.startsWith("com.hashloom.ui.") || name.startsWith("javafx."),
                "SigLIPInference 不可依賴 JavaFX / UI 元件（" + context + ": " + name + "）");
        assertFalse(name.equals("com.hashloom.service.AITaskScheduler"),
                "SigLIPInference 不可耦合背景排程器（" + context + ": " + name + "）");
    }
}
