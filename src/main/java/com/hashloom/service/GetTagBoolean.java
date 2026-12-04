package com.hashloom.service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 圖片與全域標籤特徵向量相似度與閾值判定服務
 * （對齊 architecture.md 1.2、2.2、2.3、4.3 節與階段 3-3 任務邊界）。
 *
 * <p>核心數學流程（接收已 L2 正規化之單位特徵向量 {@code u}, {@code v}）：
 * <ol>
 *   <li>計算 {@code float64} 累加之向量點積相似度：{@code s = u · v}</li>
 *   <li>套用 SigLIP 2 溫度縮放與偏移參數：{@code logit = s * exp(logitScale) + logitBias}</li>
 *   <li>套用數值穩定之 Sigmoid 函數轉為獨立二元機率：{@code p = 1 / (1 + exp(-logit))}</li>
 *   <li>依判定閾值輸出匹配結果：{@code p >= probabilityThreshold}（{@code true -> 1}，{@code false -> 0}）</li>
 * </ol>
 *
 * <p>嚴格遵守階段 3-3 任務邊界：僅做純向量數學比對；不呼叫 Tokenizer 或 ONNX Runtime、
 * 不讀寫 {@code ImageTagRepo} 或任何 Repository、不處理 {@code IsManual} 保護邏輯或背景批次排程。
 */
public class GetTagBoolean {

    /** SigLIP 2 預設溫度縮放倍率 {@code exp(logit_scale) = 112.0}。 */
    public static final double DEFAULT_TEMPERATURE_SCALE = 112.0;

    /** SigLIP 2 預設對數空間溫度參數 {@code logit_scale = ln(112.0)}。 */
    public static final double DEFAULT_LOGIT_SCALE = Math.log(DEFAULT_TEMPERATURE_SCALE);

    /** SigLIP 2 預設對比偏移參數 {@code logit_bias = -12.93}。 */
    public static final double DEFAULT_LOGIT_BIAS = -12.93;

    /**
     * Sigmoid 獨立機率預設二元判定閾值 {@code 0.03}
     * （對齊 Rule.md 第 5 條直接送入裸標籤字串時之 SigLIP 2 零樣本機率分佈，對應餘弦相似度約 {@code >= 0.0844}）。
     */
    public static final double DEFAULT_PROBABILITY_THRESHOLD = 0.03;

    private final double logitScale;
    private final double temperatureScale;
    private final double logitBias;
    private final double probabilityThreshold;

    /**
     * 建立使用 SigLIP 2 預設參數（{@code exp(logitScale)=112.0}、{@code logitBias=-12.93}、{@code threshold=0.03}）之實例。
     */
    public GetTagBoolean() {
        this(DEFAULT_LOGIT_SCALE, DEFAULT_LOGIT_BIAS, DEFAULT_PROBABILITY_THRESHOLD);
    }

    /**
     * 建立自訂 Sigmoid 機率判定閾值（搭配預設 {@code logitScale} 與 {@code logitBias}）之實例。
     *
     * @param probabilityThreshold 判定閾值，須為有限值且落於開區間 {@code (0.0, 1.0)}
     */
    public GetTagBoolean(double probabilityThreshold) {
        this(DEFAULT_LOGIT_SCALE, DEFAULT_LOGIT_BIAS, probabilityThreshold);
    }

    /**
     * 建立自訂 SigLIP 2 對數溫度縮放、偏移量與機率判定閾值之實例。
     *
     * @param logitScale           對數空間溫度參數（實際縮放倍率為 {@code exp(logitScale)}）
     * @param logitBias            線性偏移參數 {@code logit_bias}
     * @param probabilityThreshold Sigmoid 機率判定閾值，須落於開區間 {@code (0.0, 1.0)}
     */
    public GetTagBoolean(double logitScale, double logitBias, double probabilityThreshold) {
        if (!Double.isFinite(logitScale)) {
            throw new IllegalArgumentException("logitScale must be finite: " + logitScale);
        }
        double computedScale = Math.exp(logitScale);
        if (!Double.isFinite(computedScale) || computedScale <= 0.0) {
            throw new IllegalArgumentException(
                    "exp(logitScale) must be finite and positive, got: " + computedScale + " for logitScale=" + logitScale);
        }
        validateBiasAndThreshold(logitBias, probabilityThreshold);

        this.logitScale = logitScale;
        this.temperatureScale = computedScale;
        this.logitBias = logitBias;
        this.probabilityThreshold = probabilityThreshold;
    }

    private GetTagBoolean(double logitScale, double temperatureScale, double logitBias, double probabilityThreshold) {
        this.logitScale = logitScale;
        this.temperatureScale = temperatureScale;
        this.logitBias = logitBias;
        this.probabilityThreshold = probabilityThreshold;
    }

    /**
     * 直接以線性溫度縮放倍率 {@code temperatureScale = exp(logit_scale)} 建立實例。
     */
    public static GetTagBoolean withTemperatureScale(
            double temperatureScale,
            double logitBias,
            double probabilityThreshold) {
        if (!Double.isFinite(temperatureScale) || temperatureScale <= 0.0) {
            throw new IllegalArgumentException("temperatureScale must be finite and > 0: " + temperatureScale);
        }
        validateBiasAndThreshold(logitBias, probabilityThreshold);
        return new GetTagBoolean(Math.log(temperatureScale), temperatureScale, logitBias, probabilityThreshold);
    }

    private static void validateBiasAndThreshold(double logitBias, double probabilityThreshold) {
        if (!Double.isFinite(logitBias)) {
            throw new IllegalArgumentException("logitBias must be finite: " + logitBias);
        }
        if (!Double.isFinite(probabilityThreshold) || probabilityThreshold <= 0.0 || probabilityThreshold >= 1.0) {
            throw new IllegalArgumentException(
                    "probabilityThreshold must be finite and strictly within (0.0, 1.0): " + probabilityThreshold);
        }
    }

    // ------------------------------------------------------------------ Pure mathematical primitives

    /**
     * 計算兩組同維度特徵向量之點積相似度（對已 L2 正規化之向量即為餘弦相似度）。
     *
     * <p>內部採用 {@code float64}（{@code double}）累加，避免高維度向量產生浮點數累積誤差。
     *
     * @throws NullPointerException     若任一向量為 {@code null}
     * @throws IllegalArgumentException 若向量長度為 0、兩向量維度不一致，或含非有限值（{@code NaN} / {@code Infinity}）
     */
    public static double dotProduct(float[] imageVector, float[] textVector) {
        validateVector(imageVector, "imageVector");
        validateVector(textVector, "textVector");
        if (imageVector.length != textVector.length) {
            throw new IllegalArgumentException(
                    "Vector dimension mismatch: imageVector length (" + imageVector.length
                            + ") != textVector length (" + textVector.length + ")");
        }

        double sum = 0.0;
        for (int i = 0; i < imageVector.length; i++) {
            sum += (double) imageVector[i] * (double) textVector[i];
        }
        return sum;
    }

    /**
     * 數值穩定之 Sigmoid 函數：{@code σ(x) = 1 / (1 + exp(-x))}。
     *
     * <p>對正負區間分別採用 {@code exp(-x)} 與 {@code exp(x) / (1 + exp(x))}，防止極端負數引發 {@code Math.exp} 溢位。
     *
     * @throws IllegalArgumentException 若 {@code logit} 為 {@code NaN} 或 {@code Infinity}
     */
    public static double sigmoid(double logit) {
        if (!Double.isFinite(logit)) {
            throw new IllegalArgumentException("logit must be finite: " + logit);
        }
        if (logit >= 0.0) {
            double expNeg = Math.exp(-logit);
            return 1.0 / (1.0 + expNeg);
        }
        double expPos = Math.exp(logit);
        return expPos / (1.0 + expPos);
    }

    /**
     * 將點積相似度套用 SigLIP 2 溫度縮放與偏移，計算未正規化 Logit。
     */
    public double computeLogit(double dotSimilarity) {
        if (!Double.isFinite(dotSimilarity)) {
            throw new IllegalArgumentException("dotSimilarity must be finite: " + dotSimilarity);
        }
        double logit = dotSimilarity * temperatureScale + logitBias;
        if (!Double.isFinite(logit)) {
            throw new IllegalArgumentException("Computed logit overflowed to non-finite value: " + logit);
        }
        return logit;
    }

    /**
     * 計算單張圖片向量與單一標籤文字向量之 SigLIP 2 Logit。
     */
    public double computeLogit(float[] imageVector, float[] textVector) {
        return computeLogit(dotProduct(imageVector, textVector));
    }

    /**
     * 計算單張圖片向量與單一標籤文字向量之 SigLIP 2 Sigmoid 匹配機率（範圍 {@code [0.0, 1.0]}）。
     */
    public double computeProbability(float[] imageVector, float[] textVector) {
        return sigmoid(computeLogit(imageVector, textVector));
    }

    // ------------------------------------------------------------------ Boolean & 0/1 threshold decisions

    /**
     * 判定圖片特徵向量與標籤文字特徵向量是否匹配（{@code probability >= probabilityThreshold}）。
     */
    public boolean isMatch(float[] imageVector, float[] textVector) {
        return computeProbability(imageVector, textVector) >= probabilityThreshold;
    }

    /**
     * 計算圖片特徵向量與標籤文字特徵向量之整數布林匹配結果（符合為 {@code 1}，不符合為 {@code 0}）。
     */
    public int evaluate(float[] imageVector, float[] textVector) {
        return isMatch(imageVector, textVector) ? 1 : 0;
    }

    /**
     * 將單張圖片特徵向量與多筆標籤文字特徵向量清單依序比對，回傳對應之 {@code 0 / 1} 陣列。
     */
    public int[] evaluateAll(float[] imageVector, List<float[]> textVectors) {
        validateVector(imageVector, "imageVector");
        Objects.requireNonNull(textVectors, "textVectors must not be null");
        if (textVectors.isEmpty()) {
            return new int[0];
        }

        int[] matches = new int[textVectors.size()];
        for (int index = 0; index < textVectors.size(); index++) {
            float[] textVector = textVectors.get(index);
            if (textVector == null) {
                throw new NullPointerException("textVectors[" + index + "] must not be null");
            }
            matches[index] = evaluateValidatedImage(imageVector, textVector) ? 1 : 0;
        }
        return matches;
    }

    /**
     * 將單張圖片特徵向量與 {@code TagId -> TextVector} 映射表進行純向量比對，回傳 {@code TagId -> Boolean} 匹配結果。
     */
    public Map<Integer, Boolean> matchTags(float[] imageVector, Map<Integer, float[]> textVectorsByTagId) {
        validateVector(imageVector, "imageVector");
        Objects.requireNonNull(textVectorsByTagId, "textVectorsByTagId must not be null");
        if (textVectorsByTagId.isEmpty()) {
            return Map.of();
        }

        Map<Integer, Boolean> results = new LinkedHashMap<>(textVectorsByTagId.size());
        for (Map.Entry<Integer, float[]> entry : textVectorsByTagId.entrySet()) {
            Integer tagId = Objects.requireNonNull(entry.getKey(), "tagId key must not be null");
            float[] textVector = Objects.requireNonNull(
                    entry.getValue(),
                    () -> "textVector for tagId=" + tagId + " must not be null");
            results.put(tagId, evaluateValidatedImage(imageVector, textVector));
        }
        return Collections.unmodifiableMap(results);
    }

    private boolean evaluateValidatedImage(float[] validatedImageVector, float[] textVector) {
        validateVector(textVector, "textVector");
        if (validatedImageVector.length != textVector.length) {
            throw new IllegalArgumentException(
                    "Vector dimension mismatch: imageVector length (" + validatedImageVector.length
                            + ") != textVector length (" + textVector.length + ")");
        }
        double sum = 0.0;
        for (int i = 0; i < validatedImageVector.length; i++) {
            sum += (double) validatedImageVector[i] * (double) textVector[i];
        }
        return sigmoid(computeLogit(sum)) >= probabilityThreshold;
    }

    // ------------------------------------------------------------------ Accessors & validation helpers

    public double getLogitScale() {
        return logitScale;
    }

    public double getTemperatureScale() {
        return temperatureScale;
    }

    public double getLogitBias() {
        return logitBias;
    }

    public double getProbabilityThreshold() {
        return probabilityThreshold;
    }

    private static void validateVector(float[] vector, String paramName) {
        Objects.requireNonNull(vector, paramName + " must not be null");
        if (vector.length == 0) {
            throw new IllegalArgumentException(paramName + " must not be empty");
        }
        for (int i = 0; i < vector.length; i++) {
            float value = vector[i];
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException(
                        paramName + "[" + i + "] must be finite, got: " + value);
            }
        }
    }
}
