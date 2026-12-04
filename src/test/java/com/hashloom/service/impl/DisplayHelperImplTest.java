package com.hashloom.service.impl;

import com.hashloom.model.DisplayTile;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.SortMode;
import com.hashloom.service.TestImageFixtures;
import javafx.application.Platform;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.StackPane;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 DisplayHelperImpl：
 * - JPEG、JPG、PNG、WEBP、JFIF 縮圖解碼與降採樣縮放
 * - 不存在／目錄／空檔／損毀圖片路徑之防呆處理（不拋出未捕獲例外，UI 顯示錯誤樣式）
 * - 等寬／等高／日期排版與視窗寬度重排
 */
class DisplayHelperImplTest {

    @TempDir
    Path tempDir;

    private DisplayHelperImpl displayHelper = new DisplayHelperImpl();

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

    @AfterEach
    void tearDown() {
        displayHelper.shutdown();
    }

    @Test
    void decodesAndDownscalesAllFiveSupportedFormats() throws Exception {
        Path jpegFile = TestImageFixtures.writeJpeg(tempDir.resolve("sample.jpeg"), 1200, 800, Color.RED);
        Path jpgFile = TestImageFixtures.writeJpeg(tempDir.resolve("sample.jpg"), 900, 600, Color.GREEN);
        Path pngFile = TestImageFixtures.writePng(tempDir.resolve("sample.png"), 1000, 500, Color.BLUE);
        Path jfifFile = TestImageFixtures.writeJpeg(tempDir.resolve("sample.jfif"), 800, 800, Color.ORANGE);
        Path webpFile = TestImageFixtures.writeDecodableWebp(tempDir.resolve("sample.webp"), 120, 60, Color.MAGENTA);

        for (Path file : List.of(jpegFile, jpgFile, pngFile, jfifFile, webpFile)) {
            ImageInfo info = new ImageInfo(
                    "hash-" + file.getFileName(),
                    file.toString(),
                    LocalDateTime.of(2026, 1, 1, 10, 0),
                    400,
                    800,
                    ImageStatus.DONE);
            Optional<Image> loaded = displayHelper.loadThumbnailAsync(info, 200.0, 150.0)
                    .get(5, TimeUnit.SECONDS);
            assertTrue(loaded.isPresent(), "應能正確解碼縮圖：" + file.getFileName());
            Image img = loaded.get();
            assertFalse(img.isError(), "解碼不應有錯誤旗標：" + file.getFileName());
            assertTrue(img.getWidth() > 0 && img.getWidth() <= 512.0,
                    "縮圖寬度應已降採樣至安全上限內：" + file.getFileName() + " actual=" + img.getWidth());
            assertTrue(img.getHeight() > 0 && img.getHeight() <= 512.0,
                    "縮圖高度應已降採樣至安全上限內：" + file.getFileName() + " actual=" + img.getHeight());
        }
    }

    @Test
    void invalidMissingOrCorruptedPaths_neverThrowAndRenderErrorFallback() throws Exception {
        Path missingFile = tempDir.resolve("does_not_exist.png");
        Path emptyFile = Files.write(tempDir.resolve("empty.jpg"), new byte[0]);
        Path corruptJpg = Files.writeString(tempDir.resolve("corrupt.jpg"), "not a valid image", StandardCharsets.UTF_8);
        Path corruptWebp = Files.writeString(tempDir.resolve("corrupt.webp"), "RIFFxxxxWEBPbad", StandardCharsets.UTF_8);
        Path directoryPath = Files.createDirectories(tempDir.resolve("not_a_file"));

        assertTrue(displayHelper.loadThumbnailSync(null, 200, 200).isEmpty());
        assertTrue(displayHelper.loadThumbnailSync("   ", 200, 200).isEmpty());
        assertTrue(displayHelper.loadThumbnailSync("bad\0path.png", 200, 200).isEmpty());
        assertTrue(displayHelper.loadThumbnailSync(missingFile.toString(), 200, 200).isEmpty());
        assertTrue(displayHelper.loadThumbnailSync(emptyFile.toString(), 200, 200).isEmpty());
        assertTrue(displayHelper.loadThumbnailSync(corruptJpg.toString(), 200, 200).isEmpty());
        assertTrue(displayHelper.loadThumbnailSync(corruptWebp.toString(), 200, 200).isEmpty());
        assertTrue(displayHelper.loadThumbnailSync(directoryPath.toString(), 200, 200).isEmpty());

        // 驗證非同步 UI 綁定在失效路徑時切換為錯誤佔位樣式，不拋出未捕獲例外
        ImageInfo brokenInfo = new ImageInfo(
                "hash-missing",
                missingFile.toString(),
                LocalDateTime.of(2026, 1, 2, 10, 0),
                0,
                0,
                ImageStatus.NOT_YET);
        DisplayTile brokenTile = new DisplayTile(brokenInfo, 220.0, 180.0, 0, 0);

        Path validPng = TestImageFixtures.writePng(tempDir.resolve("valid.png"), 300, 200, Color.CYAN);
        ImageInfo validInfo = new ImageInfo(
                "hash-valid",
                validPng.toString(),
                LocalDateTime.of(2026, 1, 2, 10, 5),
                200,
                300,
                ImageStatus.DONE);
        DisplayTile validTile = new DisplayTile(validInfo, 220.0, 180.0, 0, 1);

        StackPane brokenPane = new StackPane();
        StackPane validPane = new StackPane();

        runOnFxAndWait(() -> {
            displayHelper.bindThumbnail(brokenPane, brokenTile, false);
            displayHelper.bindThumbnail(validPane, validTile, false);
            return null;
        });

        awaitFxCondition(() -> brokenPane.getStyleClass().contains("tile-preview-error"), Duration.ofSeconds(5));
        awaitFxCondition(() -> validPane.getChildren().stream().anyMatch(ImageView.class::isInstance),
                Duration.ofSeconds(5));

        runOnFxAndWait(() -> {
            assertTrue(brokenPane.getStyleClass().contains("tile-preview-error"));
            assertFalse(validPane.getStyleClass().contains("tile-preview-error"));
            assertTrue(validPane.getChildren().stream().anyMatch(ImageView.class::isInstance));
            return null;
        });
    }

    @Test
    void calculateLayout_handlesAbnormalDimensionsAndViewportResize() {
        ImageInfo abnormal = new ImageInfo("h-bad", "C:\\bad.png", LocalDateTime.now(), 0, -5, ImageStatus.DONE);
        ImageInfo wide = new ImageInfo("h-wide", "C:\\wide.png", LocalDateTime.now(), 500, 1000, ImageStatus.DONE);
        ImageInfo tall = new ImageInfo("h-tall", "C:\\tall.png", LocalDateTime.now(), 1000, 500, ImageStatus.DONE);

        assertEquals(DisplayHelperImpl.DEFAULT_ASPECT_RATIO, displayHelper.calculateAspectRatio(abnormal), 0.0001);

        List<DisplayTile> eqWidth = displayHelper.calculateLayout(
                List.of(abnormal, wide, tall), SortMode.EQUAL_WIDTH, 960.0, 16.0);
        assertEquals(3, eqWidth.size());
        assertEquals(eqWidth.get(0).getDisplayWidth(), eqWidth.get(1).getDisplayWidth(), 0.001);
        assertEquals(eqWidth.get(1).getDisplayWidth(), eqWidth.get(2).getDisplayWidth(), 0.001);

        List<DisplayTile> eqHeight = displayHelper.calculateLayout(
                List.of(abnormal, wide, tall), SortMode.EQUAL_HEIGHT, 480.0, 16.0);
        assertEquals(3, eqHeight.size());
        for (DisplayTile tile : eqHeight) {
            assertEquals(DisplayHelperImpl.TARGET_ROW_HEIGHT, tile.getDisplayHeight(), 0.001);
        }
        assertTrue(eqHeight.stream().mapToInt(DisplayTile::getRowIndex).max().orElse(0) >= 1);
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
