package com.hashloom.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 GetTagBoolean（階段 3-3：純向量點積相似度、SigLIP 2 Sigmoid 機率與閾值判定、
 * 向量維度／空值／非有限值檢核，以及任務邊界嚴格隔離）。
 */
class GetTagBooleanTest {

    @Test
    void dotProduct_computesAccurateCosineSimilarityForNormalizedAndHighDimVectors() {
        float[] u = {0.6f, 0.8f};
        float[] vSame = {0.6f, 0.8f};
        float[] vOpposite = {-0.6f, -0.8f};
        float[] vOrthogonal = {-0.8f, 0.6f};
        float[] vMirrored = {0.8f, 0.6f};

        assertEquals(1.0, GetTagBoolean.dotProduct(u, vSame), 1e-6);
        assertEquals(-1.0, GetTagBoolean.dotProduct(u, vOpposite), 1e-6);
        assertEquals(0.0, GetTagBoolean.dotProduct(u, vOrthogonal), 1e-7);
        assertEquals(0.96, GetTagBoolean.dotProduct(u, vMirrored), 1e-6);

        // 驗證 1152 維（SigLIP 2 So400m 維度）float64 累加精確度且不修改原始輸入陣列
        int dim = 1152;
        float component = (float) (1.0 / Math.sqrt(dim));
        float[] highDimImg = new float[dim];
        float[] highDimTxt = new float[dim];
        Arrays.fill(highDimImg, component);
        for (int i = 0; i < dim; i++) {
            highDimTxt[i] = (i < dim / 2) ? component : -component;
        }
        float[] snapshotImg = highDimImg.clone();
        float[] snapshotTxt = highDimTxt.clone();

        assertEquals(0.0, GetTagBoolean.dotProduct(highDimImg, highDimTxt), 1e-12);
        assertEquals(1.0, GetTagBoolean.dotProduct(highDimImg, snapshotImg), 1e-6);
        assertArrayEquals(snapshotImg, highDimImg, 0.0f);
        assertArrayEquals(snapshotTxt, highDimTxt, 0.0f);
    }

    @Test
    void sigmoid_isSymmetricMonotonicAndNumericallyStableAtExtremes() {
        assertEquals(0.5, GetTagBoolean.sigmoid(0.0), 1e-15);

        double[] samples = {-50.0, -12.93, -2.1972245773362196, -1.0, -0.25, 0.25, 1.0, 2.1972245773362196, 12.93, 50.0};
        double previous = -1.0;
        for (double x : samples) {
            double p = GetTagBoolean.sigmoid(x);
            double pNeg = GetTagBoolean.sigmoid(-x);
            assertTrue(p >= 0.0 && p <= 1.0);
            assertEquals(1.0, p + pNeg, 1e-15, "σ(x) + σ(-x) 必須恆等於 1");
            assertTrue(p >= previous, "Sigmoid 必須單調遞增");
            previous = p;
        }

        // -ln(9) 對應精確機率 0.1，+ln(9) 對應精確機率 0.9
        assertEquals(0.1, GetTagBoolean.sigmoid(-Math.log(9.0)), 1e-15);
        assertEquals(0.9, GetTagBoolean.sigmoid(Math.log(9.0)), 1e-15);

        // 極端正負輸入不得產生 NaN 或溢位
        assertEquals(1.0, GetTagBoolean.sigmoid(1000.0), 0.0);
        assertEquals(0.0, GetTagBoolean.sigmoid(-1000.0), 0.0);
        assertFalse(Double.isNaN(GetTagBoolean.sigmoid(-10_000.0)));
        assertFalse(Double.isNaN(GetTagBoolean.sigmoid(10_000.0)));
    }

    @Test
    void defaultSiglip2Formula_evaluatesProbabilitiesAndOutputsZeroOrOneCorrectly() {
        GetTagBoolean matcher = new GetTagBoolean();

        assertEquals(GetTagBoolean.DEFAULT_LOGIT_SCALE, matcher.getLogitScale(), 1e-12);
        assertEquals(GetTagBoolean.DEFAULT_TEMPERATURE_SCALE, matcher.getTemperatureScale(), 1e-12);
        assertEquals(GetTagBoolean.DEFAULT_LOGIT_BIAS, matcher.getLogitBias(), 1e-12);
        assertEquals(GetTagBoolean.DEFAULT_PROBABILITY_THRESHOLD, matcher.getProbabilityThreshold(), 1e-12);

        float[] imageVec = {1.0f, 0.0f, 0.0f, 0.0f};

        // 1. 完全同向單位向量 (s = 1.0) -> logit = 112 - 12.93 = 99.07 -> p ≈ 1.0 -> 1 (true)
        float[] identicalTag = {1.0f, 0.0f, 0.0f, 0.0f};
        assertEquals(99.07, matcher.computeLogit(imageVec, identicalTag), 1e-9);
        assertEquals(1.0, matcher.computeProbability(imageVec, identicalTag), 1e-12);
        assertTrue(matcher.isMatch(imageVec, identicalTag));
        assertEquals(1, matcher.evaluate(imageVec, identicalTag));

        // 2. 高於決策邊界 s* = 12.93 / 112 ≈ 0.11545 (取 s = 0.15) -> logit = 3.87 -> p ≈ 0.9796 -> 1 (true)
        float[] matchedTag = unitVectorWithFirstComponent(0.15);
        double expectedProb = 1.0 / (1.0 + Math.exp(-(0.15 * 112.0 - 12.93)));
        assertEquals(expectedProb, matcher.computeProbability(imageVec, matchedTag), 1e-5);
        assertTrue(matcher.isMatch(imageVec, matchedTag));
        assertEquals(1, matcher.evaluate(imageVec, matchedTag));

        // 2.5 裸中文標籤零樣本典型正樣本區間 (s ≈ 0.09 ~ 0.11，對應 p ≈ 0.05 ~ 0.35 >= 0.03) -> 1 (true)
        float[] rawChineseTagMatch = unitVectorWithFirstComponent(0.1069);
        assertTrue(matcher.computeProbability(imageVec, rawChineseTagMatch) >= GetTagBoolean.DEFAULT_PROBABILITY_THRESHOLD);
        assertTrue(matcher.isMatch(imageVec, rawChineseTagMatch));
        assertEquals(1, matcher.evaluate(imageVec, rawChineseTagMatch));

        // 3. 低於決策邊界 (取 s = 0.08) -> logit = -3.97 -> p ≈ 0.0185 < 0.03 -> 0 (false)
        float[] weakTag = unitVectorWithFirstComponent(0.08);
        assertTrue(matcher.computeProbability(imageVec, weakTag) < GetTagBoolean.DEFAULT_PROBABILITY_THRESHOLD);
        assertFalse(matcher.isMatch(imageVec, weakTag));
        assertEquals(0, matcher.evaluate(imageVec, weakTag));

        // 4. 正交向量 (s = 0.0) 與反向向量 (s = -1.0) 及全零安全退化向量 -> 皆為 0 (false)
        float[] orthogonalTag = {0.0f, 1.0f, 0.0f, 0.0f};
        float[] oppositeTag = {-1.0f, 0.0f, 0.0f, 0.0f};
        float[] zeroVector = {0.0f, 0.0f, 0.0f, 0.0f};

        assertEquals(0, matcher.evaluate(imageVec, orthogonalTag));
        assertEquals(0, matcher.evaluate(imageVec, oppositeTag));
        assertEquals(0, matcher.evaluate(zeroVector, identicalTag));
        assertEquals(0, matcher.evaluate(imageVec, zeroVector));
    }

    @Test
    void customParametersAndExactThresholdBoundary_respectInclusiveGreaterOrEqualRule() {
        // 設定 temperatureScale = 10.0, logitBias = -2.0, threshold = 0.5
        // 當 dot = 0.2 時，logit = 0.2 * 10.0 - 2.0 = 0.0，sigmoid(0.0) = 0.5，剛好等於閾值 0.5 -> 應判定為 1 (true)
        GetTagBoolean exactBoundaryMatcher = GetTagBoolean.withTemperatureScale(10.0, -2.0, 0.5);
        assertEquals(Math.log(10.0), exactBoundaryMatcher.getLogitScale(), 1e-12);
        assertEquals(10.0, exactBoundaryMatcher.getTemperatureScale(), 1e-12);

        float[] img = {1.0f, 0.0f};
        float[] exactBoundaryTxt = {0.2f, (float) Math.sqrt(1.0 - 0.04)};
        float[] slightlyBelowTxt = {0.1999f, (float) Math.sqrt(1.0 - 0.1999 * 0.1999)};

        assertEquals(0.0, exactBoundaryMatcher.computeLogit(img, exactBoundaryTxt), 1e-6);
        assertEquals(0.5, exactBoundaryMatcher.computeProbability(img, exactBoundaryTxt), 1e-6);
        assertTrue(exactBoundaryMatcher.isMatch(img, exactBoundaryTxt));
        assertEquals(1, exactBoundaryMatcher.evaluate(img, exactBoundaryTxt));

        assertFalse(exactBoundaryMatcher.isMatch(img, slightlyBelowTxt));
        assertEquals(0, exactBoundaryMatcher.evaluate(img, slightlyBelowTxt));

        // 驗證單參數閾值建構子：放寬閾值至 0.1 時，dot = 0.10（p ≈ 0.1506）由不匹配轉為匹配
        GetTagBoolean relaxedMatcher = new GetTagBoolean(0.1);
        float[] img4d = {1.0f, 0.0f, 0.0f, 0.0f};
        float[] moderateTag = unitVectorWithFirstComponent(0.10);
        assertEquals(0, new GetTagBoolean(0.5).evaluate(img4d, moderateTag));
        assertEquals(1, relaxedMatcher.evaluate(img4d, moderateTag));
    }

    @Test
    void evaluateAllAndMatchTags_batchCompareMultipleTagVectorsDeterministically() {
        GetTagBoolean matcher = new GetTagBoolean();
        float[] imageVec = {1.0f, 0.0f, 0.0f, 0.0f};

        float[] tagGirl = unitVectorWithFirstComponent(0.22);    // match -> 1
        float[] tagBeach = unitVectorWithFirstComponent(0.03);   // non-match -> 0
        float[] tagSwimsuit = unitVectorWithFirstComponent(0.16); // match -> 1
        float[] tagNight = {0.0f, 0.0f, -1.0f, 0.0f};            // non-match -> 0

        int[] flags = matcher.evaluateAll(imageVec, List.of(tagGirl, tagBeach, tagSwimsuit, tagNight));
        assertArrayEquals(new int[]{1, 0, 1, 0}, flags);
        assertEquals(0, matcher.evaluateAll(imageVec, List.of()).length);

        Map<Integer, float[]> tagVectors = new LinkedHashMap<>();
        tagVectors.put(10, tagGirl);
        tagVectors.put(20, tagBeach);
        tagVectors.put(30, tagSwimsuit);
        tagVectors.put(40, tagNight);

        Map<Integer, Boolean> matchedMap = matcher.matchTags(imageVec, tagVectors);
        assertEquals(List.of(10, 20, 30, 40), List.copyOf(matchedMap.keySet()));
        assertEquals(Map.of(10, true, 20, false, 30, true, 40, false), matchedMap);
        assertThrows(UnsupportedOperationException.class, () -> matchedMap.put(99, true));
        assertTrue(matcher.matchTags(imageVec, Map.of()).isEmpty());
    }

    @Test
    void validation_rejectsNullEmptyMismatchedDimensionsNonFiniteValuesAndInvalidHyperparameters() {
        GetTagBoolean matcher = new GetTagBoolean();
        float[] valid3d = {1.0f, 0.0f, 0.0f};
        float[] valid4d = {1.0f, 0.0f, 0.0f, 0.0f};

        // 空值檢核
        assertThrows(NullPointerException.class, () -> GetTagBoolean.dotProduct(null, valid3d));
        assertThrows(NullPointerException.class, () -> GetTagBoolean.dotProduct(valid3d, null));
        assertThrows(NullPointerException.class, () -> matcher.isMatch(null, valid3d));
        assertThrows(NullPointerException.class, () -> matcher.evaluate(valid3d, null));
        assertThrows(NullPointerException.class, () -> matcher.evaluateAll(null, List.of()));
        assertThrows(NullPointerException.class, () -> matcher.evaluateAll(valid3d, null));
        assertThrows(NullPointerException.class, () -> matcher.evaluateAll(valid3d, Collections.singletonList(null)));
        assertThrows(NullPointerException.class, () -> matcher.matchTags(null, Map.of()));
        assertThrows(NullPointerException.class, () -> matcher.matchTags(valid3d, null));

        Map<Integer, float[]> nullValueMap = new LinkedHashMap<>();
        nullValueMap.put(1, null);
        assertThrows(NullPointerException.class, () -> matcher.matchTags(valid3d, nullValueMap));

        Map<Integer, float[]> nullKeyMap = new LinkedHashMap<>();
        nullKeyMap.put(null, valid3d);
        assertThrows(NullPointerException.class, () -> matcher.matchTags(valid3d, nullKeyMap));

        // 空陣列與維度不一致檢核（包含集合為空時仍須先驗證 imageVector）
        assertThrows(IllegalArgumentException.class, () -> GetTagBoolean.dotProduct(new float[0], new float[0]));
        assertThrows(IllegalArgumentException.class, () -> matcher.evaluate(new float[0], valid3d));
        assertThrows(IllegalArgumentException.class, () -> matcher.evaluate(valid3d, new float[0]));
        assertThrows(IllegalArgumentException.class, () -> matcher.evaluate(valid3d, valid4d));
        assertThrows(IllegalArgumentException.class, () -> matcher.evaluateAll(new float[0], List.of()));
        assertThrows(IllegalArgumentException.class, () -> matcher.evaluateAll(valid3d, List.of(valid4d)));
        assertThrows(IllegalArgumentException.class, () -> matcher.matchTags(new float[0], Map.of()));
        assertThrows(IllegalArgumentException.class, () -> matcher.matchTags(valid3d, Map.of(1, valid4d)));

        // 非有限浮點數（NaN / ±Infinity）檢核
        assertThrows(IllegalArgumentException.class,
                () -> matcher.evaluate(new float[]{Float.NaN, 0.0f, 0.0f}, valid3d));
        assertThrows(IllegalArgumentException.class,
                () -> matcher.evaluate(valid3d, new float[]{0.0f, Float.POSITIVE_INFINITY, 0.0f}));
        assertThrows(IllegalArgumentException.class,
                () -> matcher.evaluate(valid3d, new float[]{0.0f, 0.0f, Float.NEGATIVE_INFINITY}));
        assertThrows(IllegalArgumentException.class, () -> GetTagBoolean.sigmoid(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> GetTagBoolean.sigmoid(Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> matcher.computeLogit(Double.NaN));

        // 建構子與工廠超參數邊界檢核
        assertThrows(IllegalArgumentException.class, () -> new GetTagBoolean(0.0));
        assertThrows(IllegalArgumentException.class, () -> new GetTagBoolean(-0.1));
        assertThrows(IllegalArgumentException.class, () -> new GetTagBoolean(1.0));
        assertThrows(IllegalArgumentException.class, () -> new GetTagBoolean(1.2));
        assertThrows(IllegalArgumentException.class, () -> new GetTagBoolean(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> new GetTagBoolean(Double.NaN, -10.0, 0.5));
        assertThrows(IllegalArgumentException.class, () -> new GetTagBoolean(1000.0, -10.0, 0.5)); // exp(1000) 溢位
        assertThrows(IllegalArgumentException.class, () -> new GetTagBoolean(-1000.0, -10.0, 0.5)); // exp(-1000) 下溢為 0
        assertThrows(IllegalArgumentException.class, () -> new GetTagBoolean(4.7, Double.POSITIVE_INFINITY, 0.5));
        assertThrows(IllegalArgumentException.class, () -> GetTagBoolean.withTemperatureScale(0.0, -10.0, 0.5));
        assertThrows(IllegalArgumentException.class, () -> GetTagBoolean.withTemperatureScale(-5.0, -10.0, 0.5));
        assertThrows(IllegalArgumentException.class, () -> GetTagBoolean.withTemperatureScale(Double.NaN, -10.0, 0.5));
    }

    @Test
    void getTagBooleanStrictlyRespectsStage3_3TaskBoundaries() throws IOException {
        for (Field field : GetTagBoolean.class.getDeclaredFields()) {
            assertCleanBoundaryType(field.getType(), "field " + field.getName());
        }
        for (Constructor<?> constructor : GetTagBoolean.class.getDeclaredConstructors()) {
            for (Class<?> paramType : constructor.getParameterTypes()) {
                assertCleanBoundaryType(paramType, "constructor param");
            }
        }
        for (Method method : GetTagBoolean.class.getDeclaredMethods()) {
            assertCleanBoundaryType(method.getReturnType(), "return of " + method.getName());
            for (Class<?> paramType : method.getParameterTypes()) {
                assertCleanBoundaryType(paramType, "param of " + method.getName());
            }
        }

        // 原始碼層級檢核：不得 import ONNX Runtime、DJL Tokenizer、Repository、SQL、UI、排程或檔案 I/O
        Path sourceFile = Paths.get("src", "main", "java", "com", "hashloom", "service", "GetTagBoolean.java");
        assertTrue(Files.isRegularFile(sourceFile), "應存在 GetTagBoolean.java 原始檔");
        List<String> lines = Files.readAllLines(sourceFile, StandardCharsets.UTF_8);
        for (String line : lines) {
            String trimmed = line.strip();
            if (trimmed.startsWith("import ")) {
                assertFalse(trimmed.contains("ai.onnxruntime"), "不可 import ONNX Runtime: " + trimmed);
                assertFalse(trimmed.contains("ai.djl"), "不可 import DJL Tokenizer: " + trimmed);
                assertFalse(trimmed.contains("com.hashloom.repository"), "不可 import Repository: " + trimmed);
                assertFalse(trimmed.contains("java.sql"), "不可 import java.sql: " + trimmed);
                assertFalse(trimmed.contains("com.hashloom.state"), "不可 import AIStatusState: " + trimmed);
                assertFalse(trimmed.contains("com.hashloom.ui") || trimmed.contains("javafx."),
                        "不可 import UI / JavaFX: " + trimmed);
                assertFalse(trimmed.contains("java.io.") || trimmed.contains("java.nio.file."),
                        "純向量運算不可涉及檔案 I/O: " + trimmed);
            }
        }
    }

    private static float[] unitVectorWithFirstComponent(double cosTheta) {
        double sinTheta = Math.sqrt(Math.max(0.0, 1.0 - cosTheta * cosTheta));
        return new float[]{(float) cosTheta, (float) sinTheta, 0.0f, 0.0f};
    }

    private static void assertCleanBoundaryType(Class<?> type, String context) {
        Class<?> target = type.isArray() ? type.getComponentType() : type;
        String name = target.getName();
        assertFalse(name.startsWith("ai.onnxruntime."),
                "GetTagBoolean 不可呼叫或依賴 ONNX Runtime（" + context + ": " + name + "）");
        assertFalse(name.startsWith("ai.djl."),
                "GetTagBoolean 不可呼叫或依賴 Tokenizer（" + context + ": " + name + "）");
        assertFalse(name.startsWith("com.hashloom.repository.") || name.startsWith("java.sql."),
                "GetTagBoolean 不可讀寫 ImageTagRepo 或任何 Repository（" + context + ": " + name + "）");
        assertFalse(name.startsWith("com.hashloom.state.") || name.startsWith("com.hashloom.ui.") || name.startsWith("javafx."),
                "GetTagBoolean 不可耦合狀態或 UI 層（" + context + ": " + name + "）");
        assertFalse(name.equals("com.hashloom.service.SigLIPInference")
                        || name.equals("com.hashloom.service.AITaskScheduler")
                        || name.equals("com.hashloom.service.HardwareDetector"),
                "GetTagBoolean 不可耦合推論引擎或背景排程器（" + context + ": " + name + "）");
    }
}
