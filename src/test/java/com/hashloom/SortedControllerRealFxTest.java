package com.hashloom;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.SortMode;
import com.hashloom.model.SystemStatus;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.service.DisplayHelper;
import com.hashloom.service.Sort;
import com.hashloom.service.SortTool;
import com.hashloom.service.TestImageFixtures;
import com.hashloom.service.impl.DisplayHelperImpl;
import com.hashloom.service.impl.SortImpl;
import com.hashloom.state.AIStatusState;
import com.hashloom.ui.controller.SortedController;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ToggleButton;
import javafx.scene.image.ImageView;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 SortedController 串接真實 SortImpl（SQLite BasicInfoRepo + SortTool）與 DisplayHelperImpl：
 * - 四種排序切換、單擊選取高亮、Hash 篩選與清除篩選恢復全庫顯示
 * - 非同步縮圖載入與失效路徑錯誤佔位防呆
 * - AIStatusState 監聽：loading 期間不重繪主網格，回到 stay 時觸發一次主畫面網格刷新
 */
class SortedControllerRealFxTest {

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
    void sortedController_wiresRealSortAndDisplayHelper_acrossModesSelectionFilterAndAiStatus() throws Exception {
        SQLiteConnection connection = SQLiteConnection.inDirectory(tempDir.resolve("appdata"));
        connection.initialize();
        BasicInfoRepo basicInfoRepo = new BasicInfoRepo(connection);

        Path pngPath = TestImageFixtures.writePng(tempDir.resolve("imgs/a_tall.png"), 400, 800, Color.BLUE);
        Path webpPath = TestImageFixtures.writeDecodableWebp(tempDir.resolve("imgs/b_wide.webp"), 120, 60, Color.RED);
        Path missingPath = tempDir.resolve("imgs/c_missing.jpg");

        basicInfoRepo.insertIgnoreAll(List.of(
                new ImageInfo("hash-tall", pngPath.toString(), LocalDateTime.of(2026, 1, 10, 10, 0), 800, 400, ImageStatus.DONE),
                new ImageInfo("hash-wide", webpPath.toString(), LocalDateTime.of(2026, 3, 10, 10, 0), 400, 800, ImageStatus.NOT_YET),
                new ImageInfo("hash-missing", missingPath.toString(), LocalDateTime.of(2026, 2, 10, 10, 0), 0, 0, ImageStatus.NEED_UPDATE)
        ));

        Sort realSort = new SortImpl(basicInfoRepo, new SortTool());
        DisplayHelper realDisplayHelper = new DisplayHelperImpl();
        AIStatusState statusState = new AIStatusState();
        AtomicInteger sortCallsDuringLoading = new AtomicInteger(0);

        Sort observingSort = new Sort() {
            @Override
            public boolean isLibraryEmpty() {
                return realSort.isLibraryEmpty();
            }

            @Override
            public List<ImageInfo> getSortedImages(SortMode sortMode) {
                if (statusState.getStatus() == SystemStatus.LOADING) {
                    sortCallsDuringLoading.incrementAndGet();
                }
                return realSort.getSortedImages(sortMode);
            }

            @Override
            public List<ImageInfo> getSortedImagesByHashes(java.util.Collection<String> imageHashes, SortMode sortMode) {
                return realSort.getSortedImagesByHashes(imageHashes, sortMode);
            }

            @Override
            public List<ImageInfo> sortImages(List<ImageInfo> images, SortMode sortMode) {
                return realSort.sortImages(images, sortMode);
            }
        };

        AtomicReference<SortedController> controllerRef = new AtomicReference<>();

        try {
            runOnFxAndWait(() -> {
                URL url = Objects.requireNonNull(getClass().getResource("/com/hashloom/fxml/Sorted.fxml"));
                FXMLLoader loader = new FXMLLoader(url);
                Parent root = loader.load();
                assertNotNull(root);
                SortedController controller = loader.getController();
                controllerRef.set(controller);

                controller.initializeContext(
                        observingSort,
                        realDisplayHelper,
                        statusState,
                        () -> {},
                        () -> {},
                        () -> {},
                        () -> {},
                        img -> {},
                        () -> {});

                Label imageCountLabel = getField(controller, "imageCountLabel", Label.class);
                assertEquals("共 3 張圖片", imageCountLabel.getText());
                assertEquals(SortMode.DATE_DESC, controller.getCurrentSortMode());
                return null;
            });

            // 等待非同步縮圖與失效路徑佔位都完成回填
            awaitFxCondition(() -> {
                VBox gallery = getField(controllerRef.get(), "galleryContainer", VBox.class);
                List<StackPane> previews = collectTilePreviews(gallery);
                long loadedImages = previews.stream()
                        .filter(p -> p.getChildren().stream().anyMatch(ImageView.class::isInstance))
                        .count();
                long errorFallbacks = previews.stream()
                        .filter(p -> p.getStyleClass().contains("tile-preview-error"))
                        .count();
                return loadedImages == 2 && errorFallbacks == 1;
            }, Duration.ofSeconds(5));

            runOnFxAndWait(() -> {
                SortedController controller = controllerRef.get();
                ToggleButton dateAscToggle = getField(controller, "dateAscToggle", ToggleButton.class);
                ToggleButton equalWidthToggle = getField(controller, "equalWidthToggle", ToggleButton.class);
                ToggleButton equalHeightToggle = getField(controller, "equalHeightToggle", ToggleButton.class);
                VBox gallery = getField(controller, "galleryContainer", VBox.class);
                Label selectedInfoLabel = getField(controller, "selectedInfoLabel", Label.class);
                Label imageCountLabel = getField(controller, "imageCountLabel", Label.class);
                Button clearSearchFilterButton = getField(controller, "clearSearchFilterButton", Button.class);

                // 切換四種排序模式
                dateAscToggle.fire();
                assertEquals(SortMode.DATE_ASC, controller.getCurrentSortMode());

                equalWidthToggle.fire();
                assertEquals(SortMode.EQUAL_WIDTH, controller.getCurrentSortMode());
                List<VBox> eqWidthCards = collectTileCards(gallery);
                assertEquals(3, eqWidthCards.size());
                assertEquals(eqWidthCards.get(0).getPrefWidth(), eqWidthCards.get(1).getPrefWidth(), 0.001);

                equalHeightToggle.fire();
                assertEquals(SortMode.EQUAL_HEIGHT, controller.getCurrentSortMode());
                List<VBox> eqHeightCards = collectTileCards(gallery);
                assertEquals(3, eqHeightCards.size());
                assertEquals(eqHeightCards.get(0).getPrefHeight(), eqHeightCards.get(1).getPrefHeight(), 0.001);

                // 單擊選取高亮
                VBox firstCard = eqHeightCards.get(0);
                firstCard.fireEvent(new MouseEvent(
                        MouseEvent.MOUSE_CLICKED, 10, 10, 10, 10,
                        MouseButton.PRIMARY, 1,
                        false, false, false, false,
                        true, false, false, true, false, false, null));
                assertTrue(firstCard.getStyleClass().contains("image-tile-selected"));
                assertNotNull(controller.getSelectedImage());
                assertTrue(selectedInfoLabel.getText().startsWith("已選取："));

                // 接收 ImageHash 篩選結果並清除篩選恢復全庫
                controller.applySearchResultsByHashes(List.of("hash-tall"), "少女");
                assertTrue(controller.isSearchFilterActive());
                assertEquals("篩選結果：共 1 張圖片", imageCountLabel.getText());
                assertEquals(1, collectTileCards(gallery).size());

                clearSearchFilterButton.fire();
                assertFalse(controller.isSearchFilterActive());
                assertEquals("共 3 張圖片", imageCountLabel.getText());
                assertEquals(3, collectTileCards(gallery).size());
                return null;
            });

            // 驗證 AIStatusState：loading 期間插入新圖不重繪主網格，回到 stay 時自動刷新為 4 張
            statusState.setLoading(4);
            Path extraJpg = TestImageFixtures.writeJpeg(tempDir.resolve("imgs/d_new.jpg"), 600, 600, Color.YELLOW);
            basicInfoRepo.insertIgnore(new ImageInfo(
                    "hash-new-during-loading",
                    extraJpg.toString(),
                    LocalDateTime.of(2026, 4, 1, 10, 0),
                    600,
                    600,
                    ImageStatus.NOT_YET));
            statusState.updateProgress(2, 4);
            flushFxQueue();

            runOnFxAndWait(() -> {
                Label imageCountLabel = getField(controllerRef.get(), "imageCountLabel", Label.class);
                assertEquals(0, sortCallsDuringLoading.get(), "loading 期間不可重繪主網格");
                assertEquals("共 3 張圖片", imageCountLabel.getText(), "loading 期間主網格應維持原狀");
                return null;
            });

            statusState.setStay();
            flushFxQueue();

            runOnFxAndWait(() -> {
                Label imageCountLabel = getField(controllerRef.get(), "imageCountLabel", Label.class);
                assertEquals("共 4 張圖片", imageCountLabel.getText(), "狀態回到 stay 時應自動觸發一次主畫面網格刷新");
                controllerRef.get().dispose();
                return null;
            });
        } finally {
            realDisplayHelper.shutdown();
        }
    }

    private static List<VBox> collectTileCards(VBox gallery) {
        List<VBox> cards = new ArrayList<>();
        for (Node rowNode : gallery.getChildren()) {
            if (rowNode instanceof HBox rowBox) {
                for (Node cell : rowBox.getChildren()) {
                    if (cell instanceof VBox card && card.getStyleClass().contains("image-tile")) {
                        cards.add(card);
                    }
                }
            }
        }
        return cards;
    }

    private static List<StackPane> collectTilePreviews(VBox gallery) {
        List<StackPane> previews = new ArrayList<>();
        for (VBox card : collectTileCards(gallery)) {
            for (Node child : card.getChildren()) {
                if (child instanceof StackPane stackPane && stackPane.getStyleClass().contains("tile-preview")) {
                    previews.add(stackPane);
                }
            }
        }
        return previews;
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

    private static void flushFxQueue() throws Exception {
        runOnFxAndWait(() -> null);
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
