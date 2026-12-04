package com.hashloom.ui.controller;

import javafx.application.Platform;
import javafx.scene.image.Image;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Iterator;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 純 UI 層非同步唯讀圖片預覽解碼輔助工具（供 Modifier4IMGController 與 SearchController 預覽真實檔案）。
 *
 * <p>嚴格遵守非破壞性原則與分層邊界：僅以唯讀串流讀取本地圖片並於背景 Daemon 執行緒降採樣解碼，
 * 支援 JPEG / JPG / PNG / WEBP / JFIF，不修改原始圖檔內容或修改時間，亦不依賴任何 Repository 或 Service。
 */
final class FxPreviewImageLoader {

    private static final ExecutorService PREVIEW_EXECUTOR = createDaemonExecutor();

    private FxPreviewImageLoader() {
    }

    private static ExecutorService createDaemonExecutor() {
        AtomicInteger counter = new AtomicInteger(1);
        return Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "hashloom-ui-preview-" + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });
    }

    static void loadAsync(String rawFilePath, int maxWidth, int maxHeight, Consumer<Image> onFxResult) {
        if (onFxResult == null) {
            return;
        }
        Path path = resolveExistingRegularFile(rawFilePath);
        if (path == null) {
            dispatchToFx(() -> onFxResult.accept(null));
            return;
        }
        int safeWidth = Math.max(32, maxWidth);
        int safeHeight = Math.max(32, maxHeight);
        PREVIEW_EXECUTOR.execute(() -> {
            Image decoded = decodeReadOnly(path, safeWidth, safeHeight);
            dispatchToFx(() -> onFxResult.accept(decoded));
        });
    }

    private static Path resolveExistingRegularFile(String rawFilePath) {
        if (rawFilePath == null || rawFilePath.isBlank()) {
            return null;
        }
        try {
            Path path = Paths.get(rawFilePath.strip());
            return Files.isRegularFile(path) && Files.isReadable(path) ? path : null;
        } catch (InvalidPathException | SecurityException ex) {
            return null;
        }
    }

    private static Image decodeReadOnly(Path path, int maxWidth, int maxHeight) {
        if (!isWebpPath(path)) {
            try (InputStream stream = new BufferedInputStream(Files.newInputStream(path))) {
                Image fxImage = new Image(stream, maxWidth, maxHeight, true, true);
                if (!fxImage.isError() && fxImage.getWidth() > 0 && fxImage.getHeight() > 0) {
                    return fxImage;
                }
            } catch (IOException | RuntimeException ignored) {
                // 回退由 ImageIO 解碼（支援特殊色彩空間或 WEBP）
            }
        }
        return decodeWithImageIO(path, maxWidth, maxHeight);
    }

    private static Image decodeWithImageIO(Path path, int maxWidth, int maxHeight) {
        try (InputStream fileIn = new BufferedInputStream(Files.newInputStream(path));
             ImageInputStream imageInput = ImageIO.createImageInputStream(fileIn)) {
            if (imageInput == null) {
                return null;
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(imageInput);
            while (readers.hasNext()) {
                ImageReader reader = readers.next();
                try {
                    reader.setInput(imageInput, true, true);
                    int srcW = reader.getWidth(0);
                    int srcH = reader.getHeight(0);
                    if (srcW <= 0 || srcH <= 0) {
                        continue;
                    }
                    ImageReadParam param = reader.getDefaultReadParam();
                    int subX = Math.max(1, srcW / maxWidth);
                    int subY = Math.max(1, srcH / maxHeight);
                    int sub = Math.min(subX, subY);
                    if (sub > 1) {
                        param.setSourceSubsampling(sub, sub, 0, 0);
                    }
                    BufferedImage decoded = reader.read(0, param);
                    if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) {
                        continue;
                    }
                    BufferedImage scaled = scaleDownIfNeeded(decoded, maxWidth, maxHeight);
                    return toWritableImage(scaled);
                } catch (IOException | RuntimeException ignored) {
                    // 嘗試下一個可用之 ImageReader
                } finally {
                    reader.dispose();
                }
            }
            return null;
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }

    private static BufferedImage scaleDownIfNeeded(BufferedImage source, int maxWidth, int maxHeight) {
        int srcW = source.getWidth();
        int srcH = source.getHeight();
        if (srcW <= maxWidth && srcH <= maxHeight) {
            return source;
        }
        double scale = Math.min((double) maxWidth / srcW, (double) maxHeight / srcH);
        int dstW = Math.max(1, (int) Math.round(srcW * scale));
        int dstH = Math.max(1, (int) Math.round(srcH * scale));
        int imageType = source.getColorModel().hasAlpha()
                ? BufferedImage.TYPE_INT_ARGB
                : BufferedImage.TYPE_INT_RGB;
        BufferedImage resized = new BufferedImage(dstW, dstH, imageType);
        Graphics2D g2d = resized.createGraphics();
        try {
            g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g2d.drawImage(source, 0, 0, dstW, dstH, null);
        } finally {
            g2d.dispose();
        }
        return resized;
    }

    private static WritableImage toWritableImage(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        int[] argb = new int[width * height];
        image.getRGB(0, 0, width, height, argb, 0, width);
        WritableImage fxImage = new WritableImage(width, height);
        PixelWriter writer = fxImage.getPixelWriter();
        writer.setPixels(0, 0, width, height, PixelFormat.getIntArgbInstance(), argb, 0, width);
        return fxImage;
    }

    private static boolean isWebpPath(Path path) {
        Path fileName = path.getFileName();
        return fileName != null && fileName.toString().toLowerCase(Locale.ROOT).endsWith(".webp");
    }

    private static void dispatchToFx(Runnable action) {
        try {
            if (Platform.isFxApplicationThread()) {
                action.run();
            } else {
                Platform.runLater(action);
            }
        } catch (IllegalStateException ignored) {
            action.run();
        }
    }
}
