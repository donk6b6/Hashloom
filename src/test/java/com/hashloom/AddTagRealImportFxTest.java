package com.hashloom;

import com.hashloom.model.FolderBinding;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.ScanScope;
import com.hashloom.model.SystemStatus;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ConfigManager;
import com.hashloom.repository.EmbeddingRepo;
import com.hashloom.repository.ImageTagRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.GetEXIF;
import com.hashloom.service.GetHash;
import com.hashloom.service.GetTagBoolean;
import com.hashloom.service.HardwareDetector;
import com.hashloom.service.HashTool;
import com.hashloom.service.ImageImport;
import com.hashloom.service.SigLIPInference;
import com.hashloom.service.SigLIPTestFixtures;
import com.hashloom.service.TagUpdate;
import com.hashloom.service.TestImageFixtures;
import com.hashloom.service.impl.AITaskSchedulerImpl;
import com.hashloom.service.impl.ImageImportImpl;
import com.hashloom.service.impl.TagUpdateImpl;
import com.hashloom.state.AIStatusState;
import com.hashloom.ui.controller.AddTagController;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.RadioButton;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 AddTagController 串接真實 ImageImportImpl、TagUpdateImpl 與 AITaskSchedulerImpl：
 * - 空資料夾彈出 ChosenNone 並留於 part1
 * - 有效資料夾以非阻塞 javafx.concurrent.Task（背景執行緒）執行 ImageImport.importFolder(...)
 * - part2 顯示與新增全域標籤後關閉視窗，自動觸發 AITaskScheduler [入口 B] 完成真實 ONNX 推論至 Status = done
 */
class AddTagRealImportFxTest {

    @TempDir
    Path tempDir;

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

    @Test
    void addTagController_handlesChosenNone_runsNonBlockingTaskImport_andTriggersRealSchedulerEntryB()
            throws Exception {
        Path appData = tempDir.resolve("appdata");
        SQLiteConnection connection = SQLiteConnection.inDirectory(appData);
        connection.initialize();

        BasicInfoRepo basicInfoRepo = new BasicInfoRepo(connection);
        TagDefRepo tagDefRepo = new TagDefRepo(connection);
        ImageTagRepo imageTagRepo = new ImageTagRepo(connection);
        EmbeddingRepo embeddingRepo = new EmbeddingRepo(connection);
        ConfigManager configManager = ConfigManager.inDirectory(appData);

        AtomicReference<Thread> importWorkerThread = new AtomicReference<>();
        ImageImport baseImport = new ImageImportImpl(
                new GetEXIF(), new GetHash(new HashTool()), basicInfoRepo, configManager);
        ImageImport observingRealImport = new ImageImport() {
            @Override
            public int countSupportedImages(String folderPath, ScanScope scanScope) {
                return baseImport.countSupportedImages(folderPath, scanScope);
            }

            @Override
            public List<ImageInfo> importFolder(String folderPath, ScanScope scanScope) {
                importWorkerThread.set(Thread.currentThread());
                return baseImport.importFolder(folderPath, scanScope);
            }

            @Override
            public List<ImageInfo> importFiles(List<String> filePaths) {
                return baseImport.importFiles(filePaths);
            }
        };

        TagUpdate realTagUpdate = new TagUpdateImpl(connection, tagDefRepo, basicInfoRepo);
        realTagUpdate.initDefaultTags();

        Path modelDir = tempDir.resolve("models");
        Path visionPath = SigLIPTestFixtures.writeVisionOnnxModel(
                modelDir.resolve("vision_model.onnx"), 32, 8, "image_embeds", false);
        Path textPath = SigLIPTestFixtures.writeTextOnnxModel(
                modelDir.resolve("text_model.onnx"), 64, 8, "text_embeds", true);
        Path tokenizerPath = SigLIPTestFixtures.writeHuggingFaceTokenizerJson(modelDir.resolve("tokenizer.json"));

        AIStatusState statusState = new AIStatusState();
        HardwareDetector cpuDetector = new HardwareDetector(-1) {
            @Override
            public DetectionResult detect() {
                return DetectionResult.cpu();
            }
        };
        SigLIPInference sigLipInference = new SigLIPInference(visionPath, textPath, tokenizerPath);
        AITaskSchedulerImpl realScheduler = new AITaskSchedulerImpl(
                tagDefRepo,
                basicInfoRepo,
                imageTagRepo,
                embeddingRepo,
                cpuDetector,
                sigLipInference,
                new GetTagBoolean(),
                statusState);

        Path emptyFolder = Files.createDirectories(tempDir.resolve("EmptyDir"));
        Path validFolder = Files.createDirectories(tempDir.resolve("RealImages"));
        Path subFolder = Files.createDirectories(validFolder.resolve("Sub"));
        TestImageFixtures.writePng(validFolder.resolve("img1.png"), 200, 100, Color.RED);
        TestImageFixtures.writeDecodableWebp(subFolder.resolve("img2.webp"), 300, 150, Color.BLUE);

        AtomicInteger chosenNoneCount = new AtomicInteger(0);
        AtomicBoolean windowClosed = new AtomicBoolean(false);
        AtomicBoolean standbyCallbackInvoked = new AtomicBoolean(false);
        AtomicReference<AddTagController> controllerRef = new AtomicReference<>();
        AtomicReference<Thread> fxThreadRef = new AtomicReference<>();

        try {
            runOnFxAndWait(() -> {
                fxThreadRef.set(Thread.currentThread());
                URL url = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/AddTag.fxml"));
                FXMLLoader loader = new FXMLLoader(url);
                loader.setControllerFactory(type -> new AddTagController(
                        observingRealImport,
                        realTagUpdate,
                        realScheduler,
                        path -> chosenNoneCount.incrementAndGet(),
                        () -> windowClosed.set(true),
                        () -> {},
                        () -> standbyCallbackInvoked.set(true),
                        false));
                Parent root = loader.load();
                assertNotNull(root);
                AddTagController controller = loader.getController();
                controllerRef.set(controller);

                TextField folderPathField = getField(controller, "folderPathField", TextField.class);
                RadioButton includeSubfoldersRadio = getField(controller, "includeSubfoldersRadio", RadioButton.class);
                Button part1Confirm = getField(controller, "part1ConfirmButton", Button.class);
                VBox part1Pane = getField(controller, "part1Pane", VBox.class);
                VBox part2Pane = getField(controller, "part2Pane", VBox.class);

                // 1. 空資料夾 -> 彈出 ChosenNone 且停留於 part1
                folderPathField.setText(emptyFolder.toString());
                part1Confirm.fire();
                assertEquals(1, chosenNoneCount.get());
                assertTrue(part1Pane.isVisible());
                assertFalse(part2Pane.isVisible());
                assertEquals(0L, basicInfoRepo.count());

                // 2. 有效資料夾（含子資料夾）-> 非阻塞 javafx.concurrent.Task 執行真實 importFolder 後切入 part2
                folderPathField.setText(validFolder.toString());
                includeSubfoldersRadio.setSelected(true);
                part1Confirm.fire();
                return null;
            });

            awaitFxCondition(() -> {
                AddTagController controller = controllerRef.get();
                VBox part2Pane = getField(controller, "part2Pane", VBox.class);
                return part2Pane.isVisible() && !controller.isImportingInProgress();
            }, Duration.ofSeconds(5));

            assertNotNull(importWorkerThread.get(), "importFolder 必須由 Task 背景執行緒呼叫");
            assertNotEquals(fxThreadRef.get(), importWorkerThread.get(), "importFolder 絕不可阻塞 JavaFX UI 執行緒");

            List<ImageInfo> storedBeforeScheduler = basicInfoRepo.findAll();
            assertEquals(2, storedBeforeScheduler.size());
            assertTrue(storedBeforeScheduler.stream().allMatch(img -> img.getStatus() == ImageStatus.NOT_YET));
            assertEquals(
                    List.of(new FolderBinding(validFolder.toRealPath().toString(), ScanScope.INCLUDE_SUBFOLDERS)),
                    configManager.getBoundFolders());

            // 3. 於 part2 新增新標籤「水彩」並點擊 Confirm -> 關閉視窗並自動觸發 AITaskScheduler [入口 B]
            runOnFxAndWait(() -> {
                AddTagController controller = controllerRef.get();
                Label summaryLabel = getField(controller, "importSummaryLabel", Label.class);
                TextField newTagField = getField(controller, "newTagField", TextField.class);
                Button part2Confirm = getField(controller, "part2ConfirmButton", Button.class);

                assertTrue(summaryLabel.getText().contains("2"));
                newTagField.setText("水彩");
                part2Confirm.fire();

                assertTrue(windowClosed.get());
                assertTrue(standbyCallbackInvoked.get());
                return null;
            });

            awaitFxCondition(
                    () -> !realScheduler.isRunning()
                            && statusState.getStatus() == SystemStatus.STAY
                            && basicInfoRepo.countByStatus(ImageStatus.DONE) == 2L,
                    Duration.ofSeconds(10));

            assertEquals(TagUpdateImpl.DEFAULT_TAG_NAMES.size() + 1, realTagUpdate.getAllTags().size());
            assertFalse(tagDefRepo.hasTagsWithoutTextVector(), "所有全域標籤文字向量應已由 [入口 B] 補算完成");
            assertEquals(2L, basicInfoRepo.countByStatus(ImageStatus.DONE));
            assertEquals(0L, basicInfoRepo.countByStatus(ImageStatus.NOT_YET));
            assertTrue(realScheduler.getSessionReleaseCount() >= 1, "佇列清空後應釋放 ONNX Session");
        } finally {
            sigLipInference.releaseSessions();
        }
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

    private static void awaitFxCondition(Callable<Boolean> condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(runOnFxAndWait(condition))) {
                return;
            }
            Thread.sleep(15L);
        }
        assertTrue(Boolean.TRUE.equals(runOnFxAndWait(condition)), "等待 FX 狀態條件逾時");
    }
}
