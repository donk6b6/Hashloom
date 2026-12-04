package com.hashloom;

import com.hashloom.service.HardwareDetector;
import com.hashloom.service.HardwareDetector.DetectionResult;
import com.hashloom.service.HardwareDetector.InferenceMode;
import com.hashloom.service.SigLIPInference;
import com.hashloom.util.RuntimePaths;
import javafx.application.Platform;
import javafx.scene.image.Image;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Hashloom 非模組化打包啟動入口（階段 5-2：供 Maven 可執行 JAR 與 jpackage App-Image 啟動）。
 *
 * <p>JDK 21 在未將 JavaFX 置於模組路徑（{@code --module-path}）而採 Classpath 封裝時，
 * 若主類別直接繼承 {@link javafx.application.Application}，JVM Launcher 會於進入 {@code main} 前攔截並報錯；
 * 透過本獨立啟動類別轉發至 {@link Main#main(String[])}，可確保 {@code Hashloom.exe} 於內建精簡 JRE 直接穩定啟動。
 */
public final class Launcher {

    private static final String VERIFY_ARG_PREFIX = "--verify-app-image";

    private Launcher() {
    }

    public static void main(String[] args) {
        Optional<String> verifyTarget = parseVerifyTarget(args);
        if (verifyTarget.isPresent()) {
            int exitCode = runSelfVerification(verifyTarget.get());
            System.exit(exitCode);
            return;
        }
        Main.main(args);
    }

    private static Optional<String> parseVerifyTarget(String[] args) {
        if (args == null) {
            return Optional.empty();
        }
        for (String arg : args) {
            if (arg == null) {
                continue;
            }
            if (VERIFY_ARG_PREFIX.equals(arg)) {
                return Optional.of("");
            }
            if (arg.startsWith(VERIFY_ARG_PREFIX + "=")) {
                return Optional.of(arg.substring((VERIFY_ARG_PREFIX + "=").length()).strip());
            }
        }
        return Optional.empty();
    }

    private static int runSelfVerification(String reportPathRaw) {
        Map<String, String> report = new LinkedHashMap<>();
        Path tempProbeImage = null;
        ServiceContainer container = null;
        boolean fxStarted = false;

        try {
            String javaHome = System.getProperty("java.home", "");
            String javaVersion = System.getProperty("java.version", "");
            String jpackageAppPath = System.getProperty(RuntimePaths.JPACKAGE_APP_PATH_PROPERTY, "");
            Path appBaseDir = RuntimePaths.resolveApplicationBaseDirectory();
            RuntimePaths.ResolvedModelPaths modelPaths = RuntimePaths.resolveDefaultModelPaths();
            Optional<URL> iconUrl = RuntimePaths.resolveApplicationIconUrl();

            report.put("status", "RUNNING");
            report.put("javaVersion", javaVersion);
            report.put("javaHome", javaHome);
            report.put("jpackageAppPath", jpackageAppPath);
            report.put("appBaseDir", appBaseDir.toString());
            report.put("visionModelPath", modelPaths.visionModelPath().toString());
            report.put("textModelPath", modelPaths.textModelPath().toString());
            report.put("tokenizerPath", modelPaths.tokenizerPath().toString());
            report.put("iconUrl", iconUrl.map(URL::toExternalForm).orElse(""));

            if (!Files.isRegularFile(modelPaths.visionModelPath())) {
                throw new IllegalStateException("Missing Vision ONNX model: " + modelPaths.visionModelPath());
            }
            if (!Files.isRegularFile(modelPaths.textModelPath())) {
                throw new IllegalStateException("Missing Text ONNX model: " + modelPaths.textModelPath());
            }
            if (!Files.isRegularFile(modelPaths.tokenizerPath())) {
                throw new IllegalStateException("Missing Tokenizer file: " + modelPaths.tokenizerPath());
            }

            // 1. 驗證 JavaFX Toolkit、FXML 與圖示資源可正常載入
            CountDownLatch fxLatch = new CountDownLatch(1);
            try {
                Platform.startup(fxLatch::countDown);
                fxStarted = true;
            } catch (IllegalStateException alreadyInitialized) {
                fxLatch.countDown();
                fxStarted = true;
            }
            if (!fxLatch.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out initializing JavaFX toolkit");
            }
            Optional<Image> loadedIcon = Main.loadApplicationIcon();
            if (loadedIcon.isEmpty()) {
                throw new IllegalStateException("Failed to load application icon via JavaFX Image");
            }
            if (Main.class.getResource(Main.GUIDANCE_FXML) == null
                    || Main.class.getResource(Main.SORTED_FXML) == null) {
                throw new IllegalStateException("Missing bundled FXML resources in main JAR");
            }
            report.put("javafxReady", "true");

            // 2. 驗證 SQLite JDBC（WAL 模式）、預設標籤初始化與 %LOCALAPPDATA%\Hashloom 隔離儲存
            container = ServiceContainer.createDefault();
            container.initializeDatabase();
            container.getTagUpdateService().initDefaultTags();
            int tagCount = container.getTagUpdateService().getAllTags().size();
            boolean dbExists = Files.isRegularFile(RuntimePaths.resolveDatabaseFile());
            boolean isFirstTime = container.getSettingService().isFirstTime();
            boolean configExists = Files.isRegularFile(RuntimePaths.resolveConfigFile());
            if (!dbExists || !configExists || tagCount < 6) {
                throw new IllegalStateException("Database/Config initialization incomplete: db="
                        + dbExists + ", config=" + configExists + ", tags=" + tagCount);
            }
            report.put("appDataDir", RuntimePaths.resolveAppDataDirectory().toString());
            report.put("sqliteInitialized", "true");
            report.put("defaultTagCount", Integer.toString(tagCount));
            report.put("firstTimeFlag", Boolean.toString(isFirstTime));

            // 3. 驗證 DirectML / CPU 硬體偵測與真實 SigLIP 2 Vision + Text ONNX 模型推論及記憶體釋放
            HardwareDetector detector = new HardwareDetector();
            DetectionResult detection = detector.detect();
            report.put("detectedHardwareMode", detection.mode().name());
            report.put("visionMicroBatch", Integer.toString(detection.visionMicroBatchSize()));

            tempProbeImage = Files.createTempFile("hashloom-verify-", ".png");
            writeProbePng(tempProbeImage);

            try (SigLIPInference inference = new SigLIPInference()) {
                InferenceMode loadMode = detection.mode();
                float[] textVec;
                float[] imageVec;
                try {
                    inference.loadSessions(loadMode);
                    textVec = inference.inferTextEmbedding("少女");
                    imageVec = inference.inferImageEmbedding(tempProbeImage);
                } catch (Exception | LinkageError gpuEx) {
                    if (loadMode == InferenceMode.GPU) {
                        inference.releaseSessions();
                        loadMode = InferenceMode.CPU;
                        inference.loadSessions(loadMode);
                        textVec = inference.inferTextEmbedding("少女");
                        imageVec = inference.inferImageEmbedding(tempProbeImage);
                    } else {
                        throw gpuEx;
                    }
                }
                if (textVec.length == 0 || textVec.length != imageVec.length) {
                    throw new IllegalStateException("Invalid embedding dimensions: text="
                            + textVec.length + ", image=" + imageVec.length);
                }

                report.put("activeInferenceMode", loadMode.name());
                report.put("embeddingDimension", Integer.toString(textVec.length));
                report.put("targetImageSize", inference.getTargetImageWidth() + "x" + inference.getTargetImageHeight());
                report.put("maxTokenLength", Integer.toString(inference.getMaxTokenLength()));

                inference.releaseSessions();
                report.put("sessionsReleasedCleanly", Boolean.toString(!inference.isLoaded()));
            }

            report.put("status", "SUCCESS");
            writeReport(reportPathRaw, report);
            return 0;
        } catch (Throwable ex) {
            report.put("status", "FAILED");
            report.put("errorType", ex.getClass().getName());
            report.put("errorMessage", String.valueOf(ex.getMessage()));
            StringWriter sw = new StringWriter();
            ex.printStackTrace(new PrintWriter(sw));
            report.put("stackTrace", sw.toString().replace("\r\n", " | ").replace("\n", " | "));
            writeReport(reportPathRaw, report);
            return 1;
        } finally {
            if (tempProbeImage != null) {
                try {
                    Files.deleteIfExists(tempProbeImage);
                } catch (IOException ignored) {
                }
            }
            if (container != null) {
                try {
                    container.shutdown();
                } catch (RuntimeException ignored) {
                }
            }
            if (fxStarted) {
                try {
                    Platform.exit();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private static void writeProbePng(Path target) throws IOException {
        BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(new Color(64, 156, 255));
            g.fillRect(0, 0, 64, 64);
            g.setColor(new Color(250, 210, 120));
            g.fillOval(12, 12, 40, 40);
        } finally {
            g.dispose();
        }
        if (!ImageIO.write(img, "png", target.toFile())) {
            throw new IOException("Failed to write verification probe PNG");
        }
    }

    private static void writeReport(String reportPathRaw, Map<String, String> report) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : report.entrySet()) {
            sb.append(entry.getKey()).append('=').append(entry.getValue()).append(System.lineSeparator());
        }
        String content = sb.toString();
        System.out.print(content);
        if (reportPathRaw != null && !reportPathRaw.isBlank()) {
            try {
                Path reportPath = Paths.get(reportPathRaw).toAbsolutePath().normalize();
                Path parent = reportPath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(reportPath, content, StandardCharsets.UTF_8);
            } catch (IOException ioEx) {
                System.err.println("Failed to write verification report to " + reportPathRaw + ": " + ioEx.getMessage());
            }
        }
    }
}
