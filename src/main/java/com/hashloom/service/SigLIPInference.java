package com.hashloom.service;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import ai.onnxruntime.ValueInfo;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.hashloom.service.HardwareDetector.InferenceMode;
import com.hashloom.util.RuntimePaths;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.Reader;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * SigLIP 2 模型載入、文字分詞、視覺／文字特徵推論與 ONNX Session 記憶體管理服務
 * （對齊 architecture.md 1.2、1.3、4.3，PRD.md 內建使用模型與推論架構，以及 Rule.md 第 5 條）。
 *
 * <p>核心職責：
 * <ul>
 *   <li>依 {@link InferenceMode}（{@code GPU} DirectML 或 {@code CPU}）載入 SigLIP 2 Vision / Text Encoder {@code .onnx} Session。</li>
 *   <li>圖片解碼（支援 JPEG / JPG / PNG / WEBP / JFIF）與 SigLIP 2 雙線性縮放及像素正規化前處理。</li>
 *   <li>批次視覺特徵向量推論，輸出經 L2 正規化之 {@code float[]}。</li>
 *   <li>將標籤原始字串直接送入 DJL {@link HuggingFaceTokenizer} 分詞（不套用額外 Prompt 模板），
 *       並執行批次／單筆文字特徵推論，輸出經 L2 正規化之 {@code float[]}。</li>
 *   <li>提供顯式資源釋放方法 {@link #releaseSessions()}（及 {@link #close()}），於佇列清空回到 {@code stay} 時釋放
 *       Vision / Text ONNX Session 與 Tokenizer 原生記憶體，並支援後續再次載入重用。</li>
 * </ul>
 *
 * <p>嚴格遵守階段 3-2 任務邊界：不做標籤相似度點積與閾值判定、不讀寫 SQLite Repository、
 * 不管理背景執行緒鎖，亦不操作 {@code AIStatusState} 或任何 JavaFX UI 元件。
 */
public class SigLIPInference implements AutoCloseable {

    public static final int DEFAULT_IMAGE_SIZE = 224;
    public static final int DEFAULT_MAX_TOKEN_LENGTH = 64;
    public static final long DEFAULT_PAD_TOKEN_ID = 0L;

    public static final float IMAGE_RESCALE_FACTOR = 1.0f / 255.0f;
    public static final float IMAGE_NORMALIZE_MEAN = 0.5f;
    public static final float IMAGE_NORMALIZE_STD = 0.5f;

    private static final double ZERO_NORM_EPSILON = 1e-12;
    private static final String TOKENIZER_FILE_NAME = RuntimePaths.TOKENIZER_FILE_NAME;
    private static final String TOKENIZER_CONFIG_FILE_NAME = "tokenizer_config.json";

    private static final System.Logger LOGGER = System.getLogger(SigLIPInference.class.getName());

    /**
     * SigLIP 2 模型與分詞器檔案路徑組態。
     *
     * @param visionModelPath Vision Encoder {@code .onnx} 模型路徑
     * @param textModelPath   Text Encoder {@code .onnx} 模型路徑
     * @param tokenizerPath   HuggingFace {@code tokenizer.json} 檔案（或含 {@code tokenizer.json} 之目錄）路徑
     */
    public record ModelPaths(Path visionModelPath, Path textModelPath, Path tokenizerPath) {
        public ModelPaths {
            Objects.requireNonNull(visionModelPath, "visionModelPath must not be null");
            Objects.requireNonNull(textModelPath, "textModelPath must not be null");
            Objects.requireNonNull(tokenizerPath, "tokenizerPath must not be null");
        }
    }

    /**
     * 單筆標籤分詞結果（固定序列長度）。
     *
     * @param inputIds      Token IDs（長度等於 Text Encoder 輸入序列長度，預設 64）
     * @param attentionMask Attention Mask（有效 token 為 1，padding 為 0）
     */
    public record TokenizedInput(long[] inputIds, long[] attentionMask) {
        public TokenizedInput {
            Objects.requireNonNull(inputIds, "inputIds must not be null");
            Objects.requireNonNull(attentionMask, "attentionMask must not be null");
            if (inputIds.length == 0) {
                throw new IllegalArgumentException("inputIds must not be empty");
            }
            if (inputIds.length != attentionMask.length) {
                throw new IllegalArgumentException(
                        "inputIds length (" + inputIds.length + ") != attentionMask length (" + attentionMask.length + ")");
            }
            inputIds = inputIds.clone();
            attentionMask = attentionMask.clone();
        }

        @Override
        public long[] inputIds() {
            return inputIds.clone();
        }

        @Override
        public long[] attentionMask() {
            return attentionMask.clone();
        }

        public int sequenceLength() {
            return inputIds.length;
        }
    }

    enum ImageLayout {
        NCHW,
        NHWC
    }

    private record VisionSpec(
            String inputName,
            String outputName,
            int imageWidth,
            int imageHeight,
            ImageLayout layout,
            OnnxJavaType inputType,
            long staticBatchSize) {
    }

    private record TextSpec(
            String inputIdsName,
            String attentionMaskName,
            String positionIdsName,
            String outputName,
            int sequenceLength,
            OnnxJavaType inputIdsType,
            long staticBatchSize) {
    }

    private final Supplier<ModelPaths> modelPathsSupplier;
    private final int directMlDeviceId;

    private InferenceMode activeMode;
    private OrtSession visionSession;
    private VisionSpec visionSpec;
    private OrtSession textSession;
    private TextSpec textSpec;
    private HuggingFaceTokenizer tokenizer;
    private int tokenizerSequenceLength;
    private long padTokenId = DEFAULT_PAD_TOKEN_ID;
    private boolean doLowerCaseTokenizerInput = true;

    /**
     * 建立使用預設模型搜尋路徑之推論服務實例（延遲至呼叫 {@code load*Session} 時才解析與載入模型）。
     */
    public SigLIPInference() {
        this(SigLIPInference::resolveDefaultModelPaths, HardwareDetector.DEFAULT_DIRECTML_DEVICE_ID);
    }

    /**
     * 建立指定模型目錄之推論服務實例（自動對應目錄內之 Vision / Text {@code .onnx} 與 {@code tokenizer.json}）。
     */
    public SigLIPInference(Path modelDirectory) {
        this(() -> resolveFromDirectory(Objects.requireNonNull(modelDirectory, "modelDirectory must not be null")),
                HardwareDetector.DEFAULT_DIRECTML_DEVICE_ID);
    }

    /**
     * 建立指定明確模型與分詞器檔案路徑之推論服務實例。
     */
    public SigLIPInference(Path visionModelPath, Path textModelPath, Path tokenizerPath) {
        this(new ModelPaths(visionModelPath, textModelPath, tokenizerPath),
                HardwareDetector.DEFAULT_DIRECTML_DEVICE_ID);
    }

    /**
     * 建立指定模型路徑組態與 DirectML 裝置索引之推論服務實例。
     */
    public SigLIPInference(ModelPaths modelPaths, int directMlDeviceId) {
        Objects.requireNonNull(modelPaths, "modelPaths must not be null");
        if (directMlDeviceId < 0) {
            throw new IllegalArgumentException("directMlDeviceId must be >= 0: " + directMlDeviceId);
        }
        this.modelPathsSupplier = () -> modelPaths;
        this.directMlDeviceId = directMlDeviceId;
    }

    private SigLIPInference(Supplier<ModelPaths> modelPathsSupplier, int directMlDeviceId) {
        this.modelPathsSupplier = Objects.requireNonNull(modelPathsSupplier, "modelPathsSupplier must not be null");
        this.directMlDeviceId = directMlDeviceId;
    }

    // ------------------------------------------------------------------ Session loading & explicit memory release

    /**
     * 依指定硬體推論模式（{@link InferenceMode#GPU} DirectML 或 {@link InferenceMode#CPU}）
     * 載入 SigLIP 2 Vision Encoder、Text Encoder {@code .onnx} Session 與 {@link HuggingFaceTokenizer}。
     *
     * <p>若先前已以不同模式載入，會先自動釋放既有 Session 後重新載入；若已以相同模式完整載入則直接返回。
     */
    public synchronized void loadSessions(InferenceMode mode) throws OrtException, IOException {
        Objects.requireNonNull(mode, "mode must not be null");
        if (activeMode != null && activeMode != mode) {
            releaseSessions();
        }
        boolean newlyOpened = visionSession == null && textSession == null && tokenizer == null;
        try {
            loadVisionSession(mode);
            loadTextSession(mode);
        } catch (OrtException | IOException | RuntimeException ex) {
            if (newlyOpened) {
                releaseSessions();
            }
            throw ex;
        }
    }

    /**
     * 依指定硬體推論模式載入 SigLIP 2 Vision Encoder {@code .onnx} Session。
     */
    public synchronized void loadVisionSession(InferenceMode mode) throws OrtException, IOException {
        Objects.requireNonNull(mode, "mode must not be null");
        if (activeMode != null && activeMode != mode) {
            releaseSessions();
        }
        if (visionSession != null) {
            return;
        }

        ModelPaths paths = modelPathsSupplier.get();
        Path visionPath = requireExistingRegularFile(paths.visionModelPath(), "Vision ONNX model");

        OrtSession session = createOrtSession(visionPath, mode);
        try {
            this.visionSpec = inspectVisionSession(session);
            this.visionSession = session;
            this.activeMode = mode;
        } catch (OrtException | RuntimeException ex) {
            closeQuietly(session, "visionSession (rollback)");
            throw ex;
        }
    }

    /**
     * 依指定硬體推論模式載入 SigLIP 2 Text Encoder {@code .onnx} Session 與 DJL {@link HuggingFaceTokenizer}。
     */
    public synchronized void loadTextSession(InferenceMode mode) throws OrtException, IOException {
        Objects.requireNonNull(mode, "mode must not be null");
        if (activeMode != null && activeMode != mode) {
            releaseSessions();
        }

        ModelPaths paths = modelPathsSupplier.get();
        if (textSession == null) {
            Path textPath = requireExistingRegularFile(paths.textModelPath(), "Text ONNX model");
            OrtSession session = createOrtSession(textPath, mode);
            try {
                this.textSpec = inspectTextSession(session);
                this.textSession = session;
            } catch (OrtException | RuntimeException ex) {
                closeQuietly(session, "textSession (rollback)");
                throw ex;
            }
        }

        try {
            ensureTokenizerLoaded(paths.tokenizerPath(), textSpec.sequenceLength());
            this.activeMode = mode;
        } catch (IOException | RuntimeException ex) {
            closeQuietly(textSession, "textSession (tokenizer rollback)");
            textSession = null;
            textSpec = null;
            throw ex;
        }
    }

    /**
     * 單獨載入 DJL {@link HuggingFaceTokenizer}（使用預設序列長度 {@link #DEFAULT_MAX_TOKEN_LENGTH}，若已載入 Text Encoder 則對齊其輸入長度）。
     */
    public synchronized void loadTokenizer() throws IOException {
        int targetLength = textSpec != null ? textSpec.sequenceLength() : DEFAULT_MAX_TOKEN_LENGTH;
        loadTokenizer(targetLength);
    }

    /**
     * 單獨載入 DJL {@link HuggingFaceTokenizer} 並指定固定輸出序列長度。
     */
    public synchronized void loadTokenizer(int maxSequenceLength) throws IOException {
        if (maxSequenceLength <= 0) {
            throw new IllegalArgumentException("maxSequenceLength must be positive: " + maxSequenceLength);
        }
        ModelPaths paths = modelPathsSupplier.get();
        ensureTokenizerLoaded(paths.tokenizerPath(), maxSequenceLength);
    }

    /**
     * 顯式釋放 Vision Encoder {@code OrtSession}、Text Encoder {@code OrtSession} 與 {@link HuggingFaceTokenizer} 原生記憶體。
     *
     * <p>此方法為冪等（idempotent）且不拋出受檢例外，供背景排程階段四佇列清空回到 {@code stay} 或 {@code finally} 區塊安全呼叫；
     * 釋放後本實例仍可於後續任務再次呼叫 {@link #loadSessions(InferenceMode)} 重新載入模型。
     */
    public synchronized void releaseSessions() {
        OrtSession currentVision = this.visionSession;
        OrtSession currentText = this.textSession;
        HuggingFaceTokenizer currentTokenizer = this.tokenizer;

        this.visionSession = null;
        this.visionSpec = null;
        this.textSession = null;
        this.textSpec = null;
        this.tokenizer = null;
        this.tokenizerSequenceLength = 0;
        this.padTokenId = DEFAULT_PAD_TOKEN_ID;
        this.doLowerCaseTokenizerInput = true;
        this.activeMode = null;

        closeQuietly(currentVision, "Vision OrtSession");
        closeQuietly(currentText, "Text OrtSession");
        if (currentTokenizer != null) {
            try {
                currentTokenizer.close();
            } catch (RuntimeException ex) {
                LOGGER.log(System.Logger.Level.WARNING, "Failed to close HuggingFaceTokenizer cleanly", ex);
            }
        }
    }

    @Override
    public void close() {
        releaseSessions();
    }

    public synchronized boolean isVisionSessionLoaded() {
        return visionSession != null;
    }

    public synchronized boolean isTextSessionLoaded() {
        return textSession != null;
    }

    public synchronized boolean isTokenizerLoaded() {
        return tokenizer != null;
    }

    public synchronized boolean isLoaded() {
        return visionSession != null || textSession != null || tokenizer != null;
    }

    public synchronized InferenceMode getActiveMode() {
        return activeMode;
    }

    public synchronized int getTargetImageWidth() {
        return visionSpec != null ? visionSpec.imageWidth() : DEFAULT_IMAGE_SIZE;
    }

    public synchronized int getTargetImageHeight() {
        return visionSpec != null ? visionSpec.imageHeight() : DEFAULT_IMAGE_SIZE;
    }

    public synchronized int getMaxTokenLength() {
        if (textSpec != null) {
            return textSpec.sequenceLength();
        }
        return tokenizerSequenceLength > 0 ? tokenizerSequenceLength : DEFAULT_MAX_TOKEN_LENGTH;
    }

    // ------------------------------------------------------------------ Image decoding, preprocessing & Vision inference

    /**
     * 解碼本地圖片檔案（支援 JPEG / JPG / PNG / WEBP / JFIF）。
     *
     * @throws IOException 當檔案不存在、無法讀取、大小為 0 或內容損毀無法解碼時拋出
     */
    public BufferedImage decodeImage(Path imagePath) throws IOException {
        Objects.requireNonNull(imagePath, "imagePath must not be null");
        if (!Files.isRegularFile(imagePath) || !Files.isReadable(imagePath)) {
            throw new IOException("Image file does not exist or is not readable: " + imagePath);
        }
        if (Files.size(imagePath) <= 0L) {
            throw new IOException("Image file is empty (0 bytes): " + imagePath);
        }

        try (ImageInputStream imageInput = ImageIO.createImageInputStream(imagePath.toFile())) {
            if (imageInput == null) {
                throw new IOException("Unable to open ImageInputStream for: " + imagePath);
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(imageInput);
            Throwable lastError = null;
            while (readers.hasNext()) {
                ImageReader reader = readers.next();
                try {
                    reader.setInput(imageInput, true, true);
                    BufferedImage decoded = reader.read(0);
                    if (decoded != null && decoded.getWidth() > 0 && decoded.getHeight() > 0) {
                        return decoded;
                    }
                } catch (IOException | RuntimeException ex) {
                    lastError = ex;
                } finally {
                    reader.dispose();
                }
            }
            if (lastError != null) {
                throw new IOException("Corrupted or unsupported image content: " + imagePath, lastError);
            }
            throw new IOException("No suitable ImageReader could decode image: " + imagePath);
        }
    }

    /**
     * 解碼單張圖片並依當前 Vision Encoder 目標尺寸（未載入時預設 {@code 224x224}）完成前處理。
     *
     * @return 前處理後之單圖張量資料（預設 NCHW {@code [3 * H * W]}，像素經 {@code (x/255 - 0.5) / 0.5} 正規化至 {@code [-1, 1]}）
     * @throws IOException 當圖片無法解碼或檔案損毀時拋出
     */
    public float[] preprocessImage(Path imagePath) throws IOException {
        int targetWidth;
        int targetHeight;
        ImageLayout layout;
        synchronized (this) {
            targetWidth = visionSpec != null ? visionSpec.imageWidth() : DEFAULT_IMAGE_SIZE;
            targetHeight = visionSpec != null ? visionSpec.imageHeight() : DEFAULT_IMAGE_SIZE;
            layout = visionSpec != null ? visionSpec.layout() : ImageLayout.NCHW;
        }
        BufferedImage decoded = decodeImage(imagePath);
        return preprocessBufferedImage(decoded, targetWidth, targetHeight, layout);
    }

    /**
     * 將已解碼之 {@link BufferedImage} 雙線性縮放至指定寬高並執行 SigLIP 2 RGB 正規化（NCHW 排列）。
     */
    public float[] preprocessImage(BufferedImage image, int targetWidth, int targetHeight) {
        return preprocessBufferedImage(image, targetWidth, targetHeight, ImageLayout.NCHW);
    }

    private static float[] preprocessBufferedImage(
            BufferedImage source,
            int targetWidth,
            int targetHeight,
            ImageLayout layout) {
        Objects.requireNonNull(source, "source image must not be null");
        if (targetWidth <= 0 || targetHeight <= 0) {
            throw new IllegalArgumentException(
                    "Target dimensions must be positive: " + targetWidth + "x" + targetHeight);
        }

        BufferedImage rgbImage;
        if (source.getWidth() == targetWidth
                && source.getHeight() == targetHeight
                && source.getType() == BufferedImage.TYPE_INT_RGB) {
            rgbImage = source;
        } else {
            rgbImage = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = rgbImage.createGraphics();
            try {
                graphics.setRenderingHint(
                        RenderingHints.KEY_INTERPOLATION,
                        RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                graphics.setRenderingHint(
                        RenderingHints.KEY_RENDERING,
                        RenderingHints.VALUE_RENDER_QUALITY);
                graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null);
            } finally {
                graphics.dispose();
            }
        }

        int planeSize = Math.multiplyExact(targetWidth, targetHeight);
        int[] argbPixels = new int[planeSize];
        rgbImage.getRGB(0, 0, targetWidth, targetHeight, argbPixels, 0, targetWidth);

        float[] tensor = new float[Math.multiplyExact(3, planeSize)];
        if (layout == ImageLayout.NHWC) {
            for (int i = 0; i < planeSize; i++) {
                int pixel = argbPixels[i];
                int base = i * 3;
                tensor[base] = normalizePixelChannel((pixel >>> 16) & 0xFF);
                tensor[base + 1] = normalizePixelChannel((pixel >>> 8) & 0xFF);
                tensor[base + 2] = normalizePixelChannel(pixel & 0xFF);
            }
        } else {
            int greenOffset = planeSize;
            int blueOffset = planeSize * 2;
            for (int i = 0; i < planeSize; i++) {
                int pixel = argbPixels[i];
                tensor[i] = normalizePixelChannel((pixel >>> 16) & 0xFF);
                tensor[greenOffset + i] = normalizePixelChannel((pixel >>> 8) & 0xFF);
                tensor[blueOffset + i] = normalizePixelChannel(pixel & 0xFF);
            }
        }
        return tensor;
    }

    private static float normalizePixelChannel(int channelValue) {
        return ((channelValue * IMAGE_RESCALE_FACTOR) - IMAGE_NORMALIZE_MEAN) / IMAGE_NORMALIZE_STD;
    }

    /**
     * 解碼並推論單張圖片之視覺特徵向量（L2 正規化 {@code float[]}）。
     */
    public synchronized float[] inferImageEmbedding(Path imagePath) throws IOException, OrtException {
        Objects.requireNonNull(imagePath, "imagePath must not be null");
        requireVisionSessionLoaded();
        float[] preprocessed = preprocessImage(imagePath);
        return inferImageEmbeddingsFromPreprocessed(List.of(preprocessed)).get(0);
    }

    /**
     * 批次解碼圖片並送入 SigLIP 2 Vision Encoder 計算視覺特徵向量（每筆輸出皆經 L2 正規化）。
     */
    public synchronized List<float[]> inferImageEmbeddings(List<Path> imagePaths) throws IOException, OrtException {
        Objects.requireNonNull(imagePaths, "imagePaths must not be null");
        requireVisionSessionLoaded();
        if (imagePaths.isEmpty()) {
            return List.of();
        }
        List<float[]> preprocessedBatch = new ArrayList<>(imagePaths.size());
        for (Path path : imagePaths) {
            Objects.requireNonNull(path, "imagePaths element must not be null");
            preprocessedBatch.add(preprocessImage(path));
        }
        return inferImageEmbeddingsFromPreprocessed(preprocessedBatch);
    }

    /**
     * 將已完成前處理之單圖張量清單批次送入 SigLIP 2 Vision Encoder 推論，回傳對應之 L2 正規化 {@code float[]} 清單。
     *
     * <p>供背景排程於逐圖解碼過濾損毀圖片後，將同批有效圖片一次送入 GPU / CPU 執行批次推論。
     */
    public synchronized List<float[]> inferImageEmbeddingsFromPreprocessed(List<float[]> preprocessedImages)
            throws OrtException {
        Objects.requireNonNull(preprocessedImages, "preprocessedImages must not be null");
        requireVisionSessionLoaded();
        if (preprocessedImages.isEmpty()) {
            return List.of();
        }

        int expectedElementsPerImage = Math.multiplyExact(
                3,
                Math.multiplyExact(visionSpec.imageWidth(), visionSpec.imageHeight()));
        for (int index = 0; index < preprocessedImages.size(); index++) {
            float[] item = preprocessedImages.get(index);
            if (item == null) {
                throw new IllegalArgumentException("preprocessedImages[" + index + "] must not be null");
            }
            if (item.length != expectedElementsPerImage) {
                throw new IllegalArgumentException(
                        "preprocessedImages[" + index + "] length (" + item.length
                                + ") does not match expected Vision input size (" + expectedElementsPerImage + ")");
            }
        }

        if (visionSpec.staticBatchSize() == 1L && preprocessedImages.size() > 1) {
            List<float[]> combined = new ArrayList<>(preprocessedImages.size());
            for (float[] singleImage : preprocessedImages) {
                combined.addAll(runVisionBatch(List.of(singleImage), expectedElementsPerImage));
            }
            return Collections.unmodifiableList(combined);
        }
        return Collections.unmodifiableList(runVisionBatch(preprocessedImages, expectedElementsPerImage));
    }

    private List<float[]> runVisionBatch(List<float[]> batch, int elementsPerImage) throws OrtException {
        int batchSize = batch.size();
        long[] tensorShape = visionSpec.layout() == ImageLayout.NHWC
                ? new long[]{batchSize, visionSpec.imageHeight(), visionSpec.imageWidth(), 3L}
                : new long[]{batchSize, 3L, visionSpec.imageHeight(), visionSpec.imageWidth()};

        OrtEnvironment env = OrtEnvironment.getEnvironment();
        try (OnnxTensor pixelValuesTensor = createVisionInputTensor(env, batch, elementsPerImage, tensorShape);
             OrtSession.Result result = visionSession.run(
                     Map.of(visionSpec.inputName(), pixelValuesTensor),
                     Set.of(visionSpec.outputName()))) {
            return extractAndNormalizeEmbeddings(result, visionSpec.outputName(), batchSize);
        }
    }

    private OnnxTensor createVisionInputTensor(
            OrtEnvironment env,
            List<float[]> batch,
            int elementsPerImage,
            long[] shape) throws OrtException {
        int totalElements = Math.multiplyExact(batch.size(), elementsPerImage);
        if (visionSpec.inputType() == OnnxJavaType.FLOAT16) {
            short[] fp16Buffer = new short[totalElements];
            int offset = 0;
            for (float[] imageTensor : batch) {
                for (float v : imageTensor) {
                    fp16Buffer[offset++] = Float.floatToFloat16(v);
                }
            }
            return OnnxTensor.createTensor(env, ShortBuffer.wrap(fp16Buffer), shape, OnnxJavaType.FLOAT16);
        }

        float[] flatBuffer = new float[totalElements];
        int offset = 0;
        for (float[] imageTensor : batch) {
            System.arraycopy(imageTensor, 0, flatBuffer, offset, elementsPerImage);
            offset += elementsPerImage;
        }
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(flatBuffer), shape);
    }

    // ------------------------------------------------------------------ Tag tokenization & Text inference

    /**
     * 將單一標籤原始字串直接送入 DJL {@link HuggingFaceTokenizer} 分詞（遵守 Rule.md 第 5 條，不添加任何前後綴模板）。
     */
    public synchronized TokenizedInput tokenizeTag(String tagName) {
        validateTagName(tagName);
        requireTokenizerLoaded();
        int seqLen = getMaxTokenLength();
        Encoding encoding = tokenizer.encode(normalizeTagForTokenizer(tagName));
        return padOrTruncateEncoding(encoding, seqLen, padTokenId);
    }

    /**
     * 批次將多個標籤原始字串直接送入 DJL {@link HuggingFaceTokenizer} 分詞。
     */
    public synchronized List<TokenizedInput> tokenizeTags(List<String> tagNames) {
        Objects.requireNonNull(tagNames, "tagNames must not be null");
        requireTokenizerLoaded();
        if (tagNames.isEmpty()) {
            return List.of();
        }
        List<String> normalizedTags = new ArrayList<>(tagNames.size());
        for (String tagName : tagNames) {
            validateTagName(tagName);
            normalizedTags.add(normalizeTagForTokenizer(tagName));
        }

        int seqLen = getMaxTokenLength();
        Encoding[] encodings = tokenizer.batchEncode(normalizedTags);
        List<TokenizedInput> results = new ArrayList<>(encodings.length);
        for (Encoding encoding : encodings) {
            results.add(padOrTruncateEncoding(encoding, seqLen, padTokenId));
        }
        return Collections.unmodifiableList(results);
    }

    private String normalizeTagForTokenizer(String tagName) {
        return doLowerCaseTokenizerInput ? tagName.toLowerCase(Locale.ROOT) : tagName;
    }

    /**
     * 計算單一標籤名稱之 L2 正規化文字特徵向量（{@code float[]}）。
     */
    public synchronized float[] inferTextEmbedding(String tagName) throws OrtException {
        validateTagName(tagName);
        requireTextSessionLoaded();
        return inferTextEmbeddings(List.of(tagName)).get(0);
    }

    /**
     * 批次分詞標籤原始字串並送入 SigLIP 2 Text Encoder 計算 L2 正規化文字特徵向量（{@code List<float[]>}）。
     */
    public synchronized List<float[]> inferTextEmbeddings(List<String> tagNames) throws OrtException {
        Objects.requireNonNull(tagNames, "tagNames must not be null");
        requireTextSessionLoaded();
        if (tagNames.isEmpty()) {
            return List.of();
        }

        List<TokenizedInput> tokenizedBatch = tokenizeTags(tagNames);
        if (textSpec.staticBatchSize() == 1L && tokenizedBatch.size() > 1) {
            List<float[]> combined = new ArrayList<>(tokenizedBatch.size());
            for (TokenizedInput singleInput : tokenizedBatch) {
                combined.addAll(runTextBatch(List.of(singleInput)));
            }
            return Collections.unmodifiableList(combined);
        }
        return Collections.unmodifiableList(runTextBatch(tokenizedBatch));
    }

    private List<float[]> runTextBatch(List<TokenizedInput> tokenizedBatch) throws OrtException {
        int batchSize = tokenizedBatch.size();
        int seqLen = textSpec.sequenceLength();
        long[] shape = new long[]{batchSize, seqLen};

        OrtEnvironment env = OrtEnvironment.getEnvironment();
        Map<String, OnnxTensor> inputTensors = new LinkedHashMap<>(3);
        try {
            inputTensors.put(
                    textSpec.inputIdsName(),
                    createIntegerMatrixTensor(env, tokenizedBatch, shape, textSpec.inputIdsType(), InputField.IDS));

            if (textSpec.attentionMaskName() != null) {
                NodeInfo maskNode = textSession.getInputInfo().get(textSpec.attentionMaskName());
                OnnxJavaType maskType = extractTensorJavaType(maskNode, OnnxJavaType.INT64);
                inputTensors.put(
                        textSpec.attentionMaskName(),
                        createIntegerMatrixTensor(env, tokenizedBatch, shape, maskType, InputField.MASK));
            }

            if (textSpec.positionIdsName() != null) {
                NodeInfo posNode = textSession.getInputInfo().get(textSpec.positionIdsName());
                OnnxJavaType posType = extractTensorJavaType(posNode, OnnxJavaType.INT64);
                inputTensors.put(
                        textSpec.positionIdsName(),
                        createPositionIdsTensor(env, batchSize, seqLen, shape, posType));
            }

            try (OrtSession.Result result = textSession.run(inputTensors, Set.of(textSpec.outputName()))) {
                return extractAndNormalizeEmbeddings(result, textSpec.outputName(), batchSize);
            }
        } finally {
            for (OnnxTensor tensor : inputTensors.values()) {
                closeQuietly(tensor, "text input OnnxTensor");
            }
        }
    }

    private enum InputField {
        IDS,
        MASK
    }

    private static OnnxTensor createIntegerMatrixTensor(
            OrtEnvironment env,
            List<TokenizedInput> batch,
            long[] shape,
            OnnxJavaType targetType,
            InputField field) throws OrtException {
        int batchSize = batch.size();
        int seqLen = (int) shape[1];
        int total = Math.multiplyExact(batchSize, seqLen);

        if (targetType == OnnxJavaType.INT32) {
            int[] buffer = new int[total];
            int offset = 0;
            for (TokenizedInput item : batch) {
                long[] source = field == InputField.IDS ? item.inputIds : item.attentionMask;
                for (int i = 0; i < seqLen; i++) {
                    buffer[offset++] = Math.toIntExact(source[i]);
                }
            }
            return OnnxTensor.createTensor(env, IntBuffer.wrap(buffer), shape);
        }

        long[] buffer = new long[total];
        int offset = 0;
        for (TokenizedInput item : batch) {
            long[] source = field == InputField.IDS ? item.inputIds : item.attentionMask;
            System.arraycopy(source, 0, buffer, offset, seqLen);
            offset += seqLen;
        }
        return OnnxTensor.createTensor(env, LongBuffer.wrap(buffer), shape);
    }

    private static OnnxTensor createPositionIdsTensor(
            OrtEnvironment env,
            int batchSize,
            int seqLen,
            long[] shape,
            OnnxJavaType targetType) throws OrtException {
        int total = Math.multiplyExact(batchSize, seqLen);
        if (targetType == OnnxJavaType.INT32) {
            int[] buffer = new int[total];
            int offset = 0;
            for (int b = 0; b < batchSize; b++) {
                for (int pos = 0; pos < seqLen; pos++) {
                    buffer[offset++] = pos;
                }
            }
            return OnnxTensor.createTensor(env, IntBuffer.wrap(buffer), shape);
        }

        long[] buffer = new long[total];
        int offset = 0;
        for (int b = 0; b < batchSize; b++) {
            for (int pos = 0; pos < seqLen; pos++) {
                buffer[offset++] = pos;
            }
        }
        return OnnxTensor.createTensor(env, LongBuffer.wrap(buffer), shape);
    }

    // ------------------------------------------------------------------ L2 normalization & output tensor extraction

    /**
     * 對特徵向量執行 L2 正規化（以 {@code float64} 累加計算範數，回傳單位長度 {@code float[]}）。
     *
     * <p>若輸入為全零向量（範數 {@code <= 1e-12}），安全回傳等長零向量以避免產生 {@code NaN}。
     */
    public static float[] l2Normalize(float[] vector) {
        Objects.requireNonNull(vector, "vector must not be null");
        if (vector.length == 0) {
            throw new IllegalArgumentException("vector must not be empty");
        }
        double sumSquares = 0.0;
        for (float value : vector) {
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException("Vector contains non-finite value: " + value);
            }
            sumSquares += (double) value * (double) value;
        }
        double norm = Math.sqrt(sumSquares);
        float[] normalized = new float[vector.length];
        if (norm <= ZERO_NORM_EPSILON) {
            return normalized;
        }
        for (int i = 0; i < vector.length; i++) {
            normalized[i] = (float) (vector[i] / norm);
        }
        return normalized;
    }

    private static List<float[]> extractAndNormalizeEmbeddings(
            OrtSession.Result result,
            String outputName,
            int expectedBatchSize) throws OrtException {
        OnnxValue outputValue = result.get(outputName)
                .orElseThrow(() -> new IllegalStateException("Missing expected ONNX output tensor: " + outputName));
        if (!(outputValue instanceof OnnxTensor outputTensor)) {
            throw new IllegalStateException("ONNX output '" + outputName + "' is not an OnnxTensor: "
                    + outputValue.getType());
        }

        TensorInfo info = outputTensor.getInfo();
        long[] shape = info.getShape();
        if (shape.length != 2) {
            throw new IllegalStateException("Expected 2D embedding output [batch, dim] for '"
                    + outputName + "', but got shape " + Arrays.toString(shape));
        }
        if (shape[0] != expectedBatchSize) {
            throw new IllegalStateException("Embedding batch size mismatch for '" + outputName
                    + "': expected " + expectedBatchSize + ", got " + shape[0]);
        }
        int embeddingDim = Math.toIntExact(shape[1]);
        if (embeddingDim <= 0) {
            throw new IllegalStateException("Invalid embedding dimension: " + embeddingDim);
        }

        List<float[]> embeddings = new ArrayList<>(expectedBatchSize);
        if (info.type == OnnxJavaType.FLOAT) {
            FloatBuffer floatBuffer = outputTensor.getFloatBuffer();
            for (int b = 0; b < expectedBatchSize; b++) {
                float[] raw = new float[embeddingDim];
                floatBuffer.get(raw);
                embeddings.add(l2Normalize(raw));
            }
            return embeddings;
        }
        if (info.type == OnnxJavaType.FLOAT16) {
            ShortBuffer shortBuffer = outputTensor.getShortBuffer();
            for (int b = 0; b < expectedBatchSize; b++) {
                float[] raw = new float[embeddingDim];
                for (int d = 0; d < embeddingDim; d++) {
                    raw[d] = Float.float16ToFloat(shortBuffer.get());
                }
                embeddings.add(l2Normalize(raw));
            }
            return embeddings;
        }
        throw new IllegalStateException(
                "Unsupported ONNX embedding output data type for '" + outputName + "': " + info.type);
    }

    // ------------------------------------------------------------------ Internal session & tokenizer helpers

    private OrtSession createOrtSession(Path modelPath, InferenceMode mode) throws OrtException {
        if (mode == InferenceMode.GPU) {
            HardwareDetector.ensureDirectMlRuntimeLoaded();
        }
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        String modelPathStr = modelPath.toAbsolutePath().toString();

        if (mode == InferenceMode.GPU) {
            try {
                return createDirectMlSession(env, modelPathStr, OrtSession.SessionOptions.OptLevel.ALL_OPT);
            } catch (OrtException allOptEx) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "DirectML ALL_OPT session init failed for " + modelPath.getFileName()
                                + ", retrying with BASIC_OPT: " + allOptEx.getMessage());
                return createDirectMlSession(env, modelPathStr, OrtSession.SessionOptions.OptLevel.BASIC_OPT);
            }
        }

        // CPU 模式：ONNX Runtime 1.26 的 EXTENDED/ALL_OPT (SimplifiedLayerNormFusion + InsertedPrecisionFreeCast)
        // 在載入 SigLIP 2 FP16 模型時會發生圖節點遺失 (ORT_FAIL)，因此優先採用 BASIC_OPT，必要時回退至 NO_OPT。
        try (OrtSession.SessionOptions basicOptions = new OrtSession.SessionOptions()) {
            basicOptions.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
            return env.createSession(modelPathStr, basicOptions);
        } catch (OrtException basicEx) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "CPU BASIC_OPT session init failed for " + modelPath.getFileName()
                            + ", retrying with NO_OPT: " + basicEx.getMessage());
            try (OrtSession.SessionOptions noOptOptions = new OrtSession.SessionOptions()) {
                noOptOptions.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT);
                return env.createSession(modelPathStr, noOptOptions);
            }
        }
    }

    private OrtSession createDirectMlSession(
            OrtEnvironment env,
            String modelPathStr,
            OrtSession.SessionOptions.OptLevel optLevel) throws OrtException {
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setOptimizationLevel(optLevel);
            // DirectML Execution Provider 要求關閉 Memory Pattern 並採用循序執行模式
            options.setMemoryPatternOptimization(false);
            options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
            options.addDirectML(directMlDeviceId);
            return env.createSession(modelPathStr, options);
        }
    }

    private static VisionSpec inspectVisionSession(OrtSession session) throws OrtException {
        Map<String, NodeInfo> inputs = session.getInputInfo();
        if (inputs.isEmpty()) {
            throw new IllegalStateException("Vision ONNX model has no inputs");
        }
        NodeInfo inputNode = inputs.containsKey("pixel_values")
                ? inputs.get("pixel_values")
                : inputs.values().iterator().next();

        TensorInfo inputTensorInfo = requireTensorInfo(inputNode, "Vision input");
        long[] shape = inputTensorInfo.getShape();
        ImageLayout layout = ImageLayout.NCHW;
        int height = DEFAULT_IMAGE_SIZE;
        int width = DEFAULT_IMAGE_SIZE;
        long staticBatch = shape.length >= 1 && shape[0] > 0 ? shape[0] : -1L;

        if (shape.length == 4) {
            if (shape[3] == 3L && shape[1] != 3L) {
                layout = ImageLayout.NHWC;
                if (shape[1] > 0 && shape[2] > 0) {
                    height = Math.toIntExact(shape[1]);
                    width = Math.toIntExact(shape[2]);
                }
            } else {
                layout = ImageLayout.NCHW;
                if (shape[2] > 0 && shape[3] > 0) {
                    height = Math.toIntExact(shape[2]);
                    width = Math.toIntExact(shape[3]);
                }
            }
        }

        String outputName = selectEmbeddingOutputName(
                session.getOutputInfo(),
                List.of("image_embeds", "pooler_output"),
                "Vision");

        return new VisionSpec(
                inputNode.getName(),
                outputName,
                width,
                height,
                layout,
                inputTensorInfo.type,
                staticBatch);
    }

    private static TextSpec inspectTextSession(OrtSession session) throws OrtException {
        Map<String, NodeInfo> inputs = session.getInputInfo();
        if (inputs.isEmpty()) {
            throw new IllegalStateException("Text ONNX model has no inputs");
        }
        NodeInfo inputIdsNode = inputs.containsKey("input_ids")
                ? inputs.get("input_ids")
                : inputs.values().iterator().next();

        TensorInfo idsInfo = requireTensorInfo(inputIdsNode, "Text input_ids");
        long[] shape = idsInfo.getShape();
        long staticBatch = shape.length >= 1 && shape[0] > 0 ? shape[0] : -1L;
        int seqLen = (shape.length >= 2 && shape[1] > 0)
                ? Math.toIntExact(shape[1])
                : DEFAULT_MAX_TOKEN_LENGTH;

        String attentionMaskName = inputs.containsKey("attention_mask") ? "attention_mask" : null;
        String positionIdsName = inputs.containsKey("position_ids") ? "position_ids" : null;

        String outputName = selectEmbeddingOutputName(
                session.getOutputInfo(),
                List.of("text_embeds", "pooler_output"),
                "Text");

        return new TextSpec(
                inputIdsNode.getName(),
                attentionMaskName,
                positionIdsName,
                outputName,
                seqLen,
                idsInfo.type,
                staticBatch);
    }

    private static String selectEmbeddingOutputName(
            Map<String, NodeInfo> outputs,
            List<String> preferredNames,
            String modelLabel) {
        if (outputs.isEmpty()) {
            throw new IllegalStateException(modelLabel + " ONNX model has no outputs");
        }
        for (String candidate : preferredNames) {
            NodeInfo node = outputs.get(candidate);
            if (isTwoDimensionalFloatingOutput(node)) {
                return candidate;
            }
        }
        for (Map.Entry<String, NodeInfo> entry : outputs.entrySet()) {
            if (isTwoDimensionalFloatingOutput(entry.getValue())) {
                return entry.getKey();
            }
        }
        throw new IllegalStateException(modelLabel + " ONNX model does not expose a 2D float/float16 embedding output; "
                + "available outputs: " + outputs.keySet());
    }

    private static boolean isTwoDimensionalFloatingOutput(NodeInfo nodeInfo) {
        if (nodeInfo == null) {
            return false;
        }
        ValueInfo valueInfo = nodeInfo.getInfo();
        if (!(valueInfo instanceof TensorInfo tensorInfo)) {
            return false;
        }
        return tensorInfo.getShape().length == 2
                && (tensorInfo.type == OnnxJavaType.FLOAT || tensorInfo.type == OnnxJavaType.FLOAT16);
    }

    private static TensorInfo requireTensorInfo(NodeInfo nodeInfo, String label) {
        ValueInfo valueInfo = nodeInfo.getInfo();
        if (!(valueInfo instanceof TensorInfo tensorInfo)) {
            throw new IllegalStateException(label + " '" + nodeInfo.getName() + "' is not a TensorInfo");
        }
        return tensorInfo;
    }

    private static OnnxJavaType extractTensorJavaType(NodeInfo nodeInfo, OnnxJavaType fallback) {
        if (nodeInfo != null && nodeInfo.getInfo() instanceof TensorInfo tensorInfo) {
            return tensorInfo.type;
        }
        return fallback;
    }

    private void ensureTokenizerLoaded(Path configuredTokenizerPath, int maxSequenceLength) throws IOException {
        if (tokenizer != null && tokenizerSequenceLength == maxSequenceLength) {
            return;
        }
        if (tokenizer != null) {
            try {
                tokenizer.close();
            } catch (RuntimeException ignored) {
                // 重新建立不同長度設定之 Tokenizer 前先釋放舊實例
            }
            tokenizer = null;
        }

        Path tokenizerJsonFile = resolveTokenizerJsonFile(configuredTokenizerPath);
        Path parentDir = tokenizerJsonFile.getParent();
        Path siblingConfig = parentDir != null ? parentDir.resolve(TOKENIZER_CONFIG_FILE_NAME) : null;

        Map<String, String> options = new HashMap<>();
        options.put("maxLength", Integer.toString(maxSequenceLength));
        options.put("padding", "max_length");
        options.put("truncation", "true");
        options.put("addSpecialTokens", "true");

        HuggingFaceTokenizer loadedTokenizer;
        if (siblingConfig != null && Files.isRegularFile(siblingConfig)) {
            try {
                loadedTokenizer = HuggingFaceTokenizer.builder(options)
                        .optTokenizerPath(tokenizerJsonFile)
                        .optTokenizerConfigPath(siblingConfig.toAbsolutePath().toString())
                        .build();
            } catch (RuntimeException configParseEx) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "Falling back to direct tokenizer.json loading due to tokenizer_config.json parse issue: "
                                + configParseEx.getMessage());
                loadedTokenizer = HuggingFaceTokenizer.newInstance(tokenizerJsonFile, options);
            }
        } else {
            loadedTokenizer = HuggingFaceTokenizer.newInstance(tokenizerJsonFile, options);
        }

        this.padTokenId = resolvePadTokenIdFromJson(tokenizerJsonFile, siblingConfig);
        this.doLowerCaseTokenizerInput = resolveDoLowerCaseFromConfig(siblingConfig);
        this.tokenizer = loadedTokenizer;
        this.tokenizerSequenceLength = maxSequenceLength;
    }

    private static boolean resolveDoLowerCaseFromConfig(Path tokenizerConfigFile) {
        if (tokenizerConfigFile != null && Files.isRegularFile(tokenizerConfigFile)) {
            try (Reader configReader = Files.newBufferedReader(tokenizerConfigFile, StandardCharsets.UTF_8)) {
                JsonObject configObj = JsonParser.parseReader(configReader).getAsJsonObject();
                if (configObj.has("do_lower_case") && configObj.get("do_lower_case").isJsonPrimitive()) {
                    return configObj.get("do_lower_case").getAsBoolean();
                }
            } catch (Exception ignored) {
                // 若設定檔讀取或解析異常則沿用 SigLIP 2 預設小寫正規化
            }
        }
        return true;
    }

    private static Path resolveTokenizerJsonFile(Path path) throws IOException {
        Objects.requireNonNull(path, "tokenizerPath must not be null");
        if (Files.isDirectory(path)) {
            Path candidate = path.resolve(TOKENIZER_FILE_NAME);
            return requireExistingRegularFile(candidate, "HuggingFace tokenizer.json");
        }
        return requireExistingRegularFile(path, "HuggingFace tokenizer.json");
    }

    private static long resolvePadTokenIdFromJson(Path tokenizerJsonFile, Path tokenizerConfigFile) {
        String padTokenContent = "<pad>";
        if (tokenizerConfigFile != null && Files.isRegularFile(tokenizerConfigFile)) {
            try (Reader configReader = Files.newBufferedReader(tokenizerConfigFile, StandardCharsets.UTF_8)) {
                JsonObject configObj = JsonParser.parseReader(configReader).getAsJsonObject();
                if (configObj.has("pad_token") && !configObj.get("pad_token").isJsonNull()) {
                    JsonElement padElem = configObj.get("pad_token");
                    if (padElem.isJsonPrimitive()) {
                        padTokenContent = padElem.getAsString();
                    } else if (padElem.isJsonObject() && padElem.getAsJsonObject().has("content")) {
                        padTokenContent = padElem.getAsJsonObject().get("content").getAsString();
                    }
                }
            } catch (Exception ignored) {
                // 若設定檔格式非預期則沿用預設 "<pad>"
            }
        }

        try (Reader reader = Files.newBufferedReader(tokenizerJsonFile, StandardCharsets.UTF_8)) {
            JsonObject root = JsonParser.parseReader(reader).getAsJsonObject();
            if (root.has("padding") && root.get("padding").isJsonObject()) {
                JsonObject padding = root.getAsJsonObject("padding");
                if (padding.has("pad_id") && padding.get("pad_id").isJsonPrimitive()) {
                    return padding.get("pad_id").getAsLong();
                }
            }
            if (root.has("added_tokens") && root.get("added_tokens").isJsonArray()) {
                JsonArray addedTokens = root.getAsJsonArray("added_tokens");
                for (JsonElement element : addedTokens) {
                    if (element.isJsonObject()) {
                        JsonObject tokenObj = element.getAsJsonObject();
                        if (tokenObj.has("content") && tokenObj.has("id")
                                && padTokenContent.equals(tokenObj.get("content").getAsString())) {
                            return tokenObj.get("id").getAsLong();
                        }
                    }
                }
            }
            if (root.has("model") && root.get("model").isJsonObject()) {
                JsonObject model = root.getAsJsonObject("model");
                if (model.has("vocab") && model.get("vocab").isJsonObject()) {
                    JsonObject vocab = model.getAsJsonObject("vocab");
                    if (vocab.has(padTokenContent) && vocab.get(padTokenContent).isJsonPrimitive()) {
                        return vocab.get(padTokenContent).getAsLong();
                    }
                }
            }
        } catch (Exception ignored) {
            // 回退至 SigLIP 2 / Gemma 標準預設 pad_token_id = 0
        }
        return DEFAULT_PAD_TOKEN_ID;
    }

    private static TokenizedInput padOrTruncateEncoding(Encoding encoding, int targetLength, long padId) {
        long[] rawIds = encoding.getIds();
        long[] rawMask = encoding.getAttentionMask();
        if (rawIds.length == targetLength && rawMask.length == targetLength) {
            return new TokenizedInput(rawIds, rawMask);
        }

        long[] fixedIds = new long[targetLength];
        long[] fixedMask = new long[targetLength];
        Arrays.fill(fixedIds, padId);

        int copyLength = Math.min(rawIds.length, targetLength);
        System.arraycopy(rawIds, 0, fixedIds, 0, copyLength);
        if (rawMask.length > 0) {
            int maskCopyLength = Math.min(rawMask.length, copyLength);
            System.arraycopy(rawMask, 0, fixedMask, 0, maskCopyLength);
        } else {
            Arrays.fill(fixedMask, 0, copyLength, 1L);
        }

        // 若原始序列超過最大長度且尾端為特殊結束符號（如 <eos>），保留尾端 <eos> 以維持池化位置一致
        long[] specialMask = encoding.getSpecialTokenMask();
        if (rawIds.length > targetLength
                && specialMask.length == rawIds.length
                && specialMask[rawIds.length - 1] == 1L) {
            fixedIds[targetLength - 1] = rawIds[rawIds.length - 1];
            fixedMask[targetLength - 1] = rawMask.length == rawIds.length ? rawMask[rawIds.length - 1] : 1L;
        }
        return new TokenizedInput(fixedIds, fixedMask);
    }

    private static void validateTagName(String tagName) {
        if (tagName == null) {
            throw new IllegalArgumentException("tagName must not be null");
        }
        if (tagName.isBlank()) {
            throw new IllegalArgumentException("tagName must not be blank");
        }
    }

    private void requireVisionSessionLoaded() {
        if (visionSession == null || visionSpec == null) {
            throw new IllegalStateException(
                    "SigLIP 2 Vision ONNX Session is not loaded. Call loadSessions(InferenceMode) or loadVisionSession(InferenceMode) first.");
        }
    }

    private void requireTextSessionLoaded() {
        if (textSession == null || textSpec == null || tokenizer == null) {
            throw new IllegalStateException(
                    "SigLIP 2 Text ONNX Session / Tokenizer is not loaded. Call loadSessions(InferenceMode) or loadTextSession(InferenceMode) first.");
        }
    }

    private void requireTokenizerLoaded() {
        if (tokenizer == null) {
            throw new IllegalStateException(
                    "HuggingFaceTokenizer is not loaded. Call loadTokenizer(), loadTextSession(InferenceMode), or loadSessions(InferenceMode) first.");
        }
    }

    private static Path requireExistingRegularFile(Path path, String description) throws IOException {
        if (path == null || !Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IOException(description + " file does not exist or is not readable: " + path);
        }
        return path;
    }

    private static void closeQuietly(AutoCloseable closeable, String resourceName) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ex) {
            LOGGER.log(System.Logger.Level.WARNING, "Failed to close " + resourceName + " cleanly", ex);
        }
    }

    // ------------------------------------------------------------------ Default model directory resolution

    /**
     * 解析預設之 SigLIP 2 Vision / Text {@code .onnx} 模型與 {@code tokenizer.json} 路徑
     * （同時相容開發環境與打包後之安裝目錄相對路徑）。
     */
    public static ModelPaths resolveDefaultModelPaths() {
        return toModelPaths(RuntimePaths.resolveDefaultModelPaths());
    }

    static ModelPaths resolveFromDirectory(Path modelDir) {
        return toModelPaths(RuntimePaths.resolveModelPathsFromDirectory(modelDir));
    }

    private static ModelPaths toModelPaths(RuntimePaths.ResolvedModelPaths resolved) {
        return new ModelPaths(resolved.visionModelPath(), resolved.textModelPath(), resolved.tokenizerPath());
    }
}
