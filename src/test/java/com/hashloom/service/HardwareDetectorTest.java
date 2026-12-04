package com.hashloom.service;

import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtProvider;
import com.hashloom.service.HardwareDetector.DetectionResult;
import com.hashloom.service.HardwareDetector.InferenceMode;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.EnumSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 HardwareDetector（階段 3-1：DirectML GPU 可用性偵測、GPU=32 / CPU=4 批次判定與邊界隔離）。
 */
class HardwareDetectorTest {

    @Test
    void detect_returnsGpuModeWithMicroBatch32WhenDirectMlIsAvailable() {
        HardwareDetector detector = new HardwareDetector(() -> true);

        DetectionResult result = detector.detect();

        assertEquals(InferenceMode.GPU, result.mode());
        assertEquals(32, result.visionMicroBatchSize());
        assertEquals(HardwareDetector.GPU_VISION_MICRO_BATCH, result.visionMicroBatchSize());
        assertTrue(result.isGpuAvailable());
        assertFalse(result.isCpuFallback());
        assertTrue(result.mode().isGpu());
        assertTrue(detector.isDirectMlGpuAvailable());
    }

    @Test
    void detect_returnsCpuModeWithMicroBatch4WhenDirectMlIsUnavailable() {
        HardwareDetector detector = new HardwareDetector(() -> false);

        DetectionResult result = detector.detect();

        assertEquals(InferenceMode.CPU, result.mode());
        assertEquals(4, result.visionMicroBatchSize());
        assertEquals(HardwareDetector.CPU_VISION_MICRO_BATCH, result.visionMicroBatchSize());
        assertFalse(result.isGpuAvailable());
        assertTrue(result.isCpuFallback());
        assertFalse(result.mode().isGpu());
        assertFalse(detector.isDirectMlGpuAvailable());
    }

    @Test
    void detect_gracefullyDegradesToCpuModeWhenProbeThrowsOrtExceptionOrLinkageError() {
        HardwareDetector ortExceptionDetector = new HardwareDetector(() -> {
            throw new OrtException(OrtException.OrtErrorCode.ORT_RUNTIME_EXCEPTION, "Simulated DirectML adapter failure");
        });
        HardwareDetector runtimeExceptionDetector = new HardwareDetector(() -> {
            throw new IllegalStateException("Simulated driver initialization error");
        });
        HardwareDetector linkageErrorDetector = new HardwareDetector(() -> {
            throw new UnsatisfiedLinkError("Simulated missing native DirectML.dll");
        });

        for (HardwareDetector detector : new HardwareDetector[]{
                ortExceptionDetector, runtimeExceptionDetector, linkageErrorDetector
        }) {
            DetectionResult result = detector.detect();
            assertEquals(InferenceMode.CPU, result.mode());
            assertEquals(4, result.visionMicroBatchSize());
            assertTrue(result.isCpuFallback());
            assertFalse(detector.isDirectMlGpuAvailable());
        }
    }

    @Test
    void detectionResult_enforcesModeAndMicroBatchConsistency() {
        assertThrows(NullPointerException.class, () -> new DetectionResult(null, 32));
        assertThrows(IllegalArgumentException.class, () -> new DetectionResult(InferenceMode.GPU, 4));
        assertThrows(IllegalArgumentException.class, () -> new DetectionResult(InferenceMode.CPU, 32));
        assertThrows(NullPointerException.class, () -> new HardwareDetector(null));
    }

    @Test
    void realOnnxRuntimeDirectMlIntegration_loadsDirectMlProviderAndHandlesInvalidDeviceFallback() {
        if (HardwareDetector.isWindows64Bit()) {
            HardwareDetector.ensureDirectMlRuntimeLoaded();
            EnumSet<OrtProvider> providers = OrtEnvironment.getAvailableProviders();
            assertNotNull(providers);
            assertTrue(providers.contains(OrtProvider.DIRECT_ML),
                    "Windows x64 環境下 ONNX Runtime 依賴必須包含 DIRECT_ML Execution Provider，實際為：" + providers);
        }

        // 真實環境預設裝置偵測：結果必須合法且多次呼叫一致
        HardwareDetector defaultDetector = new HardwareDetector();
        DetectionResult first = defaultDetector.detect();
        DetectionResult second = defaultDetector.detect();
        assertNotNull(first);
        assertEquals(first, second);
        assertEquals(first.mode().getVisionMicroBatchSize(), first.visionMicroBatchSize());
        assertTrue(first.visionMicroBatchSize() == 32 || first.visionMicroBatchSize() == 4);

        // 負數裝置索引與不存在之裝置索引（999）皆須透過真實路徑安全降級為 CPU（micro-batch = 4）
        DetectionResult negativeDevice = new HardwareDetector(-1).detect();
        assertEquals(InferenceMode.CPU, negativeDevice.mode());
        assertEquals(4, negativeDevice.visionMicroBatchSize());

        DetectionResult nonExistentDevice = new HardwareDetector(999).detect();
        assertEquals(InferenceMode.CPU, nonExistentDevice.mode());
        assertEquals(4, nonExistentDevice.visionMicroBatchSize());
    }

    @Test
    void hardwareDetectorStrictlyRespectsStage3_1TaskBoundaries() {
        for (Field field : HardwareDetector.class.getDeclaredFields()) {
            assertCleanBoundaryType(field.getType(), "field " + field.getName());
        }
        for (Constructor<?> constructor : HardwareDetector.class.getDeclaredConstructors()) {
            for (Class<?> paramType : constructor.getParameterTypes()) {
                assertCleanBoundaryType(paramType, "constructor param");
            }
        }
        for (Method method : HardwareDetector.class.getDeclaredMethods()) {
            assertCleanBoundaryType(method.getReturnType(), "return of " + method.getName());
            for (Class<?> paramType : method.getParameterTypes()) {
                assertCleanBoundaryType(paramType, "param of " + method.getName());
            }
        }
    }

    private static void assertCleanBoundaryType(Class<?> type, String context) {
        String name = type.getName();
        assertFalse(name.startsWith("com.hashloom.state."),
                "HardwareDetector 不可操作 AIStatusState（" + context + ": " + name + "）");
        assertFalse(name.startsWith("com.hashloom.ui.") || name.startsWith("javafx."),
                "HardwareDetector 不可觸發 JavaFX / CPU.fxml 視窗（" + context + ": " + name + "）");
        assertFalse(name.startsWith("com.hashloom.repository.") || name.startsWith("java.sql."),
                "HardwareDetector 不可觸碰資料庫或 Repository（" + context + ": " + name + "）");
        assertFalse(name.equals("com.hashloom.service.AITaskScheduler"),
                "HardwareDetector 不可耦合排程器邏輯（" + context + ": " + name + "）");
    }
}
