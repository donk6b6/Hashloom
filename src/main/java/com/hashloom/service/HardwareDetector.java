package com.hashloom.service;

import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtProvider;
import ai.onnxruntime.OrtSession;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.CodeSource;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 硬體環境偵測服務（對齊 architecture.md 1.2、4.2 與 PRD.md 雙硬體模式適配）。
 *
 * <p>僅負責偵測當前系統是否具備可用之 DirectML GPU，並回傳推論模式與對應視覺 {@code micro-batch} 大小：
 * <ul>
 *   <li>{@link InferenceMode#GPU}：DirectML GPU 可用，視覺 {@code micro-batch = 32}</li>
 *   <li>{@link InferenceMode#CPU}：無可用 DirectML GPU 時自動降級，視覺 {@code micro-batch = 4}</li>
 * </ul>
 *
 * <p>本類別嚴格遵守任務邊界：不載入 {@code .onnx} 模型、不操作 {@code AIStatusState}、
 * 不觸發 {@code CPU.fxml} 警告視窗，亦不涉及資料庫或排程控制。
 */
public class HardwareDetector {

    public static final int GPU_VISION_MICRO_BATCH = 32;
    public static final int CPU_VISION_MICRO_BATCH = 4;
    public static final int DEFAULT_DIRECTML_DEVICE_ID = 0;

    private static final String DIRECTML_DLL_NAME = "DirectML.dll";
    private static final String DIRECTML_CLASSPATH_RESOURCE = "/com/hashloom/native/win-x64/DirectML.dll";
    private static final String DIRECTML_EXTRACT_DIR_NAME = "hashloom-ort-directml-1.26.0";
    private static final AtomicBoolean DIRECTML_RUNTIME_INIT_ATTEMPTED = new AtomicBoolean(false);

    /**
     * 推論硬體模式與對應視覺推論批次大小。
     */
    public enum InferenceMode {
        GPU(GPU_VISION_MICRO_BATCH),
        CPU(CPU_VISION_MICRO_BATCH);

        private final int visionMicroBatchSize;

        InferenceMode(int visionMicroBatchSize) {
            this.visionMicroBatchSize = visionMicroBatchSize;
        }

        public int getVisionMicroBatchSize() {
            return visionMicroBatchSize;
        }

        public boolean isGpu() {
            return this == GPU;
        }
    }

    /**
     * 硬體偵測結果值物件。
     *
     * @param mode                 推論模式（{@link InferenceMode#GPU} 或 {@link InferenceMode#CPU}）
     * @param visionMicroBatchSize 對應視覺推論 micro-batch 大小（GPU = 32、CPU = 4）
     */
    public record DetectionResult(InferenceMode mode, int visionMicroBatchSize) {
        public DetectionResult {
            Objects.requireNonNull(mode, "mode must not be null");
            if (visionMicroBatchSize != mode.getVisionMicroBatchSize()) {
                throw new IllegalArgumentException(
                        "visionMicroBatchSize (" + visionMicroBatchSize + ") does not match mode "
                                + mode + " (" + mode.getVisionMicroBatchSize() + ")");
            }
        }

        public static DetectionResult gpu() {
            return new DetectionResult(InferenceMode.GPU, GPU_VISION_MICRO_BATCH);
        }

        public static DetectionResult cpu() {
            return new DetectionResult(InferenceMode.CPU, CPU_VISION_MICRO_BATCH);
        }

        public boolean isGpuAvailable() {
            return mode == InferenceMode.GPU;
        }

        public boolean isCpuFallback() {
            return mode == InferenceMode.CPU;
        }
    }

    @FunctionalInterface
    interface DirectMlProbe {
        boolean isDirectMlAvailable() throws Exception;
    }

    private final DirectMlProbe directMlProbe;

    /**
     * 建立預設硬體偵測器（檢測預設裝置索引 {@code 0} 之 DirectML GPU）。
     */
    public HardwareDetector() {
        this(DEFAULT_DIRECTML_DEVICE_ID);
    }

    /**
     * 建立指定 DirectML 裝置索引之硬體偵測器。
     */
    public HardwareDetector(int deviceId) {
        this(() -> probeDirectMlDevice(deviceId));
    }

    /**
     * 供單元測試注入自訂探測邏輯之建構子。
     */
    HardwareDetector(DirectMlProbe directMlProbe) {
        this.directMlProbe = Objects.requireNonNull(directMlProbe, "directMlProbe must not be null");
    }

    /**
     * 執行 DirectML GPU 可用性偵測，回傳對應推論模式（GPU / CPU）與視覺 micro-batch（32 / 4）。
     * 若底層驅動不支援、僅有軟體渲染卡或發生原生載入異常，皆安全降級為 CPU（micro-batch = 4）。
     */
    public DetectionResult detect() {
        try {
            if (directMlProbe.isDirectMlAvailable()) {
                return DetectionResult.gpu();
            }
        } catch (Exception | LinkageError ignored) {
            // 無可用 DirectML 硬體、系統缺少相容驅動或 JNI 載入失敗時安全降級至 CPU 模式
        }
        return DetectionResult.cpu();
    }

    /**
     * 查詢當前環境是否具備可用之 DirectML GPU。
     */
    public boolean isDirectMlGpuAvailable() {
        return detect().isGpuAvailable();
    }

    /**
     * 於 Windows x64 環境預先載入隨附之獨立版 {@code DirectML.dll}（冪等執行）。
     *
     * <p>Windows 10 系統目錄內建之舊版 {@code DirectML.dll (1.0)} 不支援 ONNX Runtime 所需特徵層級；
     * 於 {@link OrtEnvironment} 初始化前先行載入新版 {@code DirectML.dll}，可確保硬體偵測與後續模型推論正確綁定。
     */
    public static void ensureDirectMlRuntimeLoaded() {
        if (!isWindows64Bit() || !DIRECTML_RUNTIME_INIT_ATTEMPTED.compareAndSet(false, true)) {
            return;
        }
        synchronized (HardwareDetector.class) {
            if (tryLoadSidecarDirectMlDll()) {
                return;
            }
            tryLoadClasspathDirectMlDll();
        }
    }

    private static boolean probeDirectMlDevice(int deviceId) throws Exception {
        if (deviceId < 0 || !isWindows64Bit()) {
            return false;
        }
        ensureDirectMlRuntimeLoaded();

        EnumSet<OrtProvider> providers = OrtEnvironment.getAvailableProviders();
        if (providers == null || !providers.contains(OrtProvider.DIRECT_ML)) {
            return false;
        }

        OrtEnvironment.getEnvironment();
        try (OrtSession.SessionOptions sessionOptions = new OrtSession.SessionOptions()) {
            sessionOptions.addDirectML(deviceId);
            return true;
        }
    }

    static boolean isWindows64Bit() {
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String osArch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return osName.contains("win") && osArch.contains("64");
    }

    private static boolean tryLoadSidecarDirectMlDll() {
        Path workingDirCandidate = Paths.get(DIRECTML_DLL_NAME).toAbsolutePath().normalize();
        if (trySystemLoad(workingDirCandidate)) {
            return true;
        }

        try {
            CodeSource codeSource = HardwareDetector.class.getProtectionDomain().getCodeSource();
            if (codeSource != null && codeSource.getLocation() != null) {
                Path codePath = Paths.get(codeSource.getLocation().toURI());
                Path baseDir = Files.isDirectory(codePath) ? codePath : codePath.getParent();
                if (baseDir != null) {
                    if (trySystemLoad(baseDir.resolve(DIRECTML_DLL_NAME))) {
                        return true;
                    }
                    if (trySystemLoad(baseDir.resolve("native").resolve("win-x64").resolve(DIRECTML_DLL_NAME))) {
                        return true;
                    }
                }
            }
        } catch (URISyntaxException | RuntimeException ignored) {
            // 忽略路徑解析例外，繼續嘗試由 classpath 資源載入
        }
        return false;
    }

    private static void tryLoadClasspathDirectMlDll() {
        try (InputStream resourceStream = HardwareDetector.class.getResourceAsStream(DIRECTML_CLASSPATH_RESOURCE)) {
            if (resourceStream == null) {
                return;
            }
            Path extractDir = Paths.get(System.getProperty("java.io.tmpdir"), DIRECTML_EXTRACT_DIR_NAME);
            Files.createDirectories(extractDir);
            Path targetDll = extractDir.resolve(DIRECTML_DLL_NAME);

            if (!Files.isRegularFile(targetDll) || Files.size(targetDll) == 0L) {
                Path stagingFile = Files.createTempFile(extractDir, "DirectML-", ".tmp");
                try {
                    Files.copy(resourceStream, stagingFile, StandardCopyOption.REPLACE_EXISTING);
                    try {
                        Files.move(stagingFile, targetDll, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (IOException moveFailed) {
                        if (!Files.isRegularFile(targetDll)) {
                            Files.move(stagingFile, targetDll, StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                } finally {
                    Files.deleteIfExists(stagingFile);
                }
            }
            trySystemLoad(targetDll);
        } catch (IOException | RuntimeException ignored) {
            // 若無法解壓縮則回退使用系統預設動態連結庫搜尋順序
        }
    }

    private static boolean trySystemLoad(Path dllPath) {
        if (dllPath == null || !Files.isRegularFile(dllPath)) {
            return false;
        }
        try {
            System.load(dllPath.toAbsolutePath().toString());
            return true;
        } catch (LinkageError | SecurityException ignored) {
            return false;
        }
    }
}
