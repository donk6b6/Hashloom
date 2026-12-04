package com.hashloom.service.impl;

import com.hashloom.model.DisplayTile;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import com.hashloom.model.SortMode;
import com.hashloom.service.DisplayHelper;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;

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
import java.lang.ref.SoftReference;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DisplayHelper 正式實作（階段 2-3，無內部模組依賴）。
 *
 * <p>核心職責：
 * <ul>
 *   <li>依等寬（EQUAL_WIDTH）、等高（EQUAL_HEIGHT）、建立日期遞減／遞增（DATE_DESC / DATE_ASC）模式計算排版座標，
 *       並支援視窗寬度變動時重新排版。</li>
 *   <li>使用受限背景執行緒池與 SoftReference LRU 快取執行非同步縮圖解碼與降採樣縮放，
 *       避免大量原圖直接載入造成 UI 卡頓或 OOM。</li>
 *   <li>完整支援 JPEG、JPG、PNG、WEBP、JFIF 解碼顯示（WEBP 透過 ImageIO + TwelveMonkeys 解碼並轉為 JavaFX WritableImage）。</li>
 *   <li>失效路徑防呆：檔案不存在、無法讀取或內容損毀時，顯示安全錯誤佔位樣式且絕不拋出未捕獲例外。</li>
 * </ul>
 */
public class DisplayHelperImpl implements DisplayHelper {

    public static final double DEFAULT_ASPECT_RATIO = 1.0;
    public static final double MIN_LAYOUT_ASPECT_RATIO = 0.25;
    public static final double MAX_LAYOUT_ASPECT_RATIO = 4.0;

    public static final double TARGET_COLUMN_WIDTH = 220.0;
    public static final double TARGET_ROW_HEIGHT = 190.0;
    public static final double DATE_TILE_HEIGHT = 180.0;
    public static final double MIN_TILE_WIDTH = 100.0;
    public static final double MIN_TILE_HEIGHT = 100.0;
    public static final double MAX_TILE_HEIGHT = 420.0;

    private static final double MIN_THUMBNAIL_PX = 64.0;
    private static final double MAX_THUMBNAIL_PX = 512.0;
    private static final double HIDPI_SCALE = 1.5;
    private static final int MAX_CACHE_ENTRIES = 256;
    private static final String GENERATION_PROP_KEY = "hashloom.thumb.generation";
    private static final String ERROR_STYLE_CLASS = "tile-preview-error";

    private static final System.Logger LOGGER = System.getLogger(DisplayHelperImpl.class.getName());

    private final ExecutorService thumbnailExecutor;
    private final AtomicLong renderGeneration = new AtomicLong(0L);
    private final Map<String, SoftReference<Image>> thumbnailCache;

    public DisplayHelperImpl() {
        this(createDefaultExecutor());
    }

    DisplayHelperImpl(ExecutorService thumbnailExecutor) {
        this.thumbnailExecutor = thumbnailExecutor == null ? createDefaultExecutor() : thumbnailExecutor;
        this.thumbnailCache = Collections.synchronizedMap(
                new LinkedHashMap<>(64, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, SoftReference<Image>> eldest) {
                        return size() > MAX_CACHE_ENTRIES;
                    }
                });
    }

    private static ExecutorService createDefaultExecutor() {
        int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        AtomicInteger counter = new AtomicInteger(1);
        return Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "hashloom-thumbnail-" + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });
    }

    // ------------------------------------------------------------------ layout calculation

    @Override
    public List<DisplayTile> calculateLayout(
            List<ImageInfo> images,
            SortMode sortMode,
            double viewportWidth,
            double spacing) {
        if (images == null || images.isEmpty()) {
            return List.of();
        }
        List<ImageInfo> validImages = new ArrayList<>(images.size());
        for (ImageInfo image : images) {
            if (image != null) {
                validImages.add(image);
            }
        }
        if (validImages.isEmpty()) {
            return List.of();
        }

        double safeViewport = sanitizeViewportWidth(viewportWidth);
        double safeSpacing = sanitizeSpacing(spacing);
        SortMode effectiveMode = sortMode == null ? SortMode.DATE_DESC : sortMode;

        if (effectiveMode == SortMode.EQUAL_HEIGHT) {
            return calculateEqualHeightLayout(validImages, safeViewport, safeSpacing);
        }
        return calculateColumnGridLayout(validImages, effectiveMode, safeViewport, safeSpacing);
    }

    @Override
    public double calculateAspectRatio(ImageInfo imageInfo) {
        if (imageInfo == null) {
            return DEFAULT_ASPECT_RATIO;
        }
        int width = imageInfo.getWidth();
        int length = imageInfo.getLength();
        if (width <= 0 || length <= 0) {
            return DEFAULT_ASPECT_RATIO;
        }
        double ratio = (double) width / (double) length;
        return Double.isFinite(ratio) && ratio > 0.0 ? ratio : DEFAULT_ASPECT_RATIO;
    }

    private List<DisplayTile> calculateEqualHeightLayout(
            List<ImageInfo> images,
            double safeViewport,
            double safeSpacing) {
        List<DisplayTile> tiles = new ArrayList<>(images.size());
        int rowIndex = 0;
        int colIndex = 0;
        double currentRowWidth = 0.0;

        for (ImageInfo image : images) {
            double clampedRatio = clampLayoutAspectRatio(calculateAspectRatio(image));
            double rawWidth = TARGET_ROW_HEIGHT * clampedRatio;
            double tileWidth = clamp(rawWidth, Math.min(MIN_TILE_WIDTH, safeViewport), safeViewport);

            if (colIndex > 0 && currentRowWidth + safeSpacing + tileWidth > safeViewport) {
                rowIndex++;
                colIndex = 0;
                currentRowWidth = 0.0;
            }
            tiles.add(new DisplayTile(image, tileWidth, TARGET_ROW_HEIGHT, rowIndex, colIndex));
            currentRowWidth += (colIndex == 0 ? tileWidth : safeSpacing + tileWidth);
            colIndex++;
        }
        return tiles;
    }

    private List<DisplayTile> calculateColumnGridLayout(
            List<ImageInfo> images,
            SortMode mode,
            double safeViewport,
            double safeSpacing) {
        int columns = Math.max(1, (int) Math.floor((safeViewport + safeSpacing) / (TARGET_COLUMN_WIDTH + safeSpacing)));
        double columnWidth = Math.max(MIN_TILE_WIDTH, (safeViewport - safeSpacing * (columns - 1)) / columns);

        List<DisplayTile> tiles = new ArrayList<>(images.size());
        for (int index = 0; index < images.size(); index++) {
            ImageInfo image = images.get(index);
            int rowIndex = index / columns;
            int colIndex = index % columns;
            double tileHeight;
            if (mode == SortMode.EQUAL_WIDTH) {
                double clampedRatio = clampLayoutAspectRatio(calculateAspectRatio(image));
                tileHeight = clamp(columnWidth / clampedRatio, MIN_TILE_HEIGHT, MAX_TILE_HEIGHT);
            } else {
                tileHeight = DATE_TILE_HEIGHT;
            }
            tiles.add(new DisplayTile(image, columnWidth, tileHeight, rowIndex, colIndex));
        }
        return tiles;
    }

    // ------------------------------------------------------------------ async thumbnail loading & UI binding

    @Override
    public CompletableFuture<Optional<Image>> loadThumbnailAsync(
            ImageInfo imageInfo,
            double targetWidth,
            double targetHeight) {
        if (imageInfo == null || imageInfo.getFilePath() == null || imageInfo.getFilePath().isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        String filePath = imageInfo.getFilePath();
        int reqWidth = computeRequestedPixels(targetWidth);
        int reqHeight = computeRequestedPixels(targetHeight);

        Image cached = getCachedThumbnail(filePath, reqWidth, reqHeight);
        if (cached != null) {
            return CompletableFuture.completedFuture(Optional.of(cached));
        }

        try {
            return CompletableFuture.supplyAsync(
                    () -> loadThumbnailSync(filePath, reqWidth, reqHeight),
                    thumbnailExecutor
            ).exceptionally(ex -> {
                LOGGER.log(System.Logger.Level.WARNING, "Async thumbnail task failed for: " + filePath, ex);
                return Optional.empty();
            });
        } catch (RejectedExecutionException ex) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
    }

    /**
     * 同步解碼並縮放單張圖片縮圖（絕不拋出未捕獲例外，失效或損毀檔案一律回傳 {@link Optional#empty()}）。
     */
    public Optional<Image> loadThumbnailSync(String filePath, double targetWidth, double targetHeight) {
        if (filePath == null || filePath.isBlank()) {
            return Optional.empty();
        }
        int reqWidth = computeRequestedPixels(targetWidth);
        int reqHeight = computeRequestedPixels(targetHeight);

        Image cached = getCachedThumbnail(filePath, reqWidth, reqHeight);
        if (cached != null) {
            return Optional.of(cached);
        }

        Path path;
        try {
            path = Paths.get(filePath.strip());
            if (!Files.isRegularFile(path) || !Files.isReadable(path) || Files.size(path) <= 0L) {
                return Optional.empty();
            }
        } catch (InvalidPathException | IOException | SecurityException ex) {
            return Optional.empty();
        }

        try {
            Image decoded = isWebpFile(path)
                    ? decodeWithImageIO(path, reqWidth, reqHeight)
                    : decodeWithJavaFxOrFallback(path, reqWidth, reqHeight);
            if (decoded != null && !decoded.isError() && decoded.getWidth() > 0 && decoded.getHeight() > 0) {
                putCachedThumbnail(filePath, reqWidth, reqHeight, decoded);
                return Optional.of(decoded);
            }
        } catch (Exception ex) {
            LOGGER.log(System.Logger.Level.WARNING, "Failed to decode thumbnail safely: " + filePath, ex);
        }
        return Optional.empty();
    }

    @Override
    public void bindThumbnail(StackPane previewArea, DisplayTile tile, boolean systemLoading) {
        if (previewArea == null || tile == null) {
            return;
        }
        ImageInfo info = tile.getImageInfo();
        long currentGen = renderGeneration.get();
        previewArea.getProperties().put(GENERATION_PROP_KEY, currentGen);
        previewArea.getStyleClass().remove(ERROR_STYLE_CLASS);

        double previewWidth = Math.max(80.0, tile.getDisplayWidth() - 16.0);
        double previewHeight = Math.max(80.0, tile.getDisplayHeight() - 16.0);

        // 先顯示輕量佔位圖與狀態角標，避免等待磁碟解碼阻塞 UI
        renderPlaceholderState(previewArea, info, systemLoading);

        loadThumbnailAsync(info, previewWidth, previewHeight).thenAccept(imageOpt -> {
            Runnable applyUi = () -> {
                if (!isCurrentGeneration(previewArea, currentGen)) {
                    return;
                }
                if (imageOpt.isPresent()) {
                    renderLoadedThumbnail(previewArea, imageOpt.get(), info, systemLoading, previewWidth, previewHeight);
                } else {
                    renderErrorFallback(previewArea, info, systemLoading);
                }
            };
            if (Platform.isFxApplicationThread()) {
                applyUi.run();
            } else {
                Platform.runLater(applyUi);
            }
        });
    }

    @Override
    public void cancelPendingLoads() {
        renderGeneration.incrementAndGet();
    }

    @Override
    public void shutdown() {
        cancelPendingLoads();
        thumbnailCache.clear();
        thumbnailExecutor.shutdownNow();
    }

    // ------------------------------------------------------------------ UI rendering helpers

    private boolean isCurrentGeneration(StackPane previewArea, long expectedGen) {
        if (renderGeneration.get() != expectedGen) {
            return false;
        }
        Object prop = previewArea.getProperties().get(GENERATION_PROP_KEY);
        return prop instanceof Long token && token == expectedGen;
    }

    private void renderPlaceholderState(StackPane previewArea, ImageInfo info, boolean systemLoading) {
        previewArea.getChildren().clear();
        boolean isDone = info.getStatus() == ImageStatus.DONE;
        Region centerIcon = new Region();
        centerIcon.getStyleClass().add(isDone ? "icon-image-placeholder" : "icon-spinner-arc");
        previewArea.getChildren().add(centerIcon);
        attachStatusBadge(previewArea, info, systemLoading);
    }

    private void renderLoadedThumbnail(
            StackPane previewArea,
            Image image,
            ImageInfo info,
            boolean systemLoading,
            double previewWidth,
            double previewHeight) {
        previewArea.getStyleClass().remove(ERROR_STYLE_CLASS);
        previewArea.getChildren().clear();

        ImageView imageView = new ImageView(image);
        imageView.setPreserveRatio(true);
        imageView.setSmooth(true);
        imageView.setFitWidth(previewWidth);
        imageView.setFitHeight(previewHeight);

        Rectangle clip = new Rectangle();
        clip.setArcWidth(12.0);
        clip.setArcHeight(12.0);
        clip.widthProperty().bind(previewArea.widthProperty());
        clip.heightProperty().bind(previewArea.heightProperty());
        previewArea.setClip(clip);

        previewArea.getChildren().add(imageView);
        attachStatusBadge(previewArea, info, systemLoading);
    }

    private void renderErrorFallback(StackPane previewArea, ImageInfo info, boolean systemLoading) {
        previewArea.setClip(null);
        previewArea.getChildren().clear();
        if (!previewArea.getStyleClass().contains(ERROR_STYLE_CLASS)) {
            previewArea.getStyleClass().add(ERROR_STYLE_CLASS);
        }

        VBox errorBox = new VBox(6.0);
        errorBox.setAlignment(Pos.CENTER);

        Region placeholderIcon = new Region();
        placeholderIcon.getStyleClass().add("icon-image-placeholder-small");

        Label errorLabel = new Label("無法載入圖片");
        errorLabel.getStyleClass().add("caption-label");

        errorBox.getChildren().addAll(placeholderIcon, errorLabel);
        previewArea.getChildren().add(errorBox);
        attachStatusBadge(previewArea, info, systemLoading);
    }

    private void attachStatusBadge(StackPane previewArea, ImageInfo info, boolean systemLoading) {
        boolean isDone = info.getStatus() == ImageStatus.DONE;
        if (systemLoading && isDone) {
            Label doneBadge = new Label("Done");
            doneBadge.getStyleClass().add("status-badge");
            StackPane.setAlignment(doneBadge, Pos.TOP_RIGHT);
            StackPane.setMargin(doneBadge, new Insets(2.0));
            previewArea.getChildren().add(doneBadge);
        } else if (!isDone) {
            Label pendingBadge = new Label(info.getStatus().getValue());
            pendingBadge.getStyleClass().add("status-badge");
            StackPane.setAlignment(pendingBadge, Pos.TOP_RIGHT);
            StackPane.setMargin(pendingBadge, new Insets(2.0));
            previewArea.getChildren().add(pendingBadge);
        }
    }

    // ------------------------------------------------------------------ image decoding & scaling

    private static Image decodeWithJavaFxOrFallback(Path path, int reqWidth, int reqHeight) {
        try (InputStream stream = new BufferedInputStream(Files.newInputStream(path))) {
            Image fxImage = new Image(stream, reqWidth, reqHeight, true, true);
            if (!fxImage.isError() && fxImage.getWidth() > 0 && fxImage.getHeight() > 0) {
                return fxImage;
            }
        } catch (IOException | RuntimeException ignored) {
            // 轉由 ImageIO 備援解碼（支援特殊色彩設定或副檔名與內容不符之 WEBP）
        }
        return decodeWithImageIO(path, reqWidth, reqHeight);
    }

    private static Image decodeWithImageIO(Path path, int reqWidth, int reqHeight) {
        try (ImageInputStream imageInput = ImageIO.createImageInputStream(path.toFile())) {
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
                    int subX = Math.max(1, srcW / Math.max(1, reqWidth));
                    int subY = Math.max(1, srcH / Math.max(1, reqHeight));
                    int sub = Math.min(subX, subY);
                    if (sub > 1) {
                        param.setSourceSubsampling(sub, sub, 0, 0);
                    }
                    BufferedImage source = reader.read(0, param);
                    if (source == null || source.getWidth() <= 0 || source.getHeight() <= 0) {
                        continue;
                    }
                    BufferedImage scaled = scaleDownIfNeeded(source, reqWidth, reqHeight);
                    return convertToFxImage(scaled);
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

        int type = source.getColorModel().hasAlpha()
                ? BufferedImage.TYPE_INT_ARGB
                : BufferedImage.TYPE_INT_RGB;
        BufferedImage resized = new BufferedImage(dstW, dstH, type);
        Graphics2D graphics = resized.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(source, 0, 0, dstW, dstH, null);
        } finally {
            graphics.dispose();
        }
        return resized;
    }

    private static WritableImage convertToFxImage(BufferedImage bufferedImage) {
        int width = bufferedImage.getWidth();
        int height = bufferedImage.getHeight();
        int[] argb = new int[width * height];
        bufferedImage.getRGB(0, 0, width, height, argb, 0, width);

        WritableImage fxImage = new WritableImage(width, height);
        PixelWriter writer = fxImage.getPixelWriter();
        writer.setPixels(0, 0, width, height, PixelFormat.getIntArgbInstance(), argb, 0, width);
        return fxImage;
    }

    private static boolean isWebpFile(Path path) {
        Path fileName = path.getFileName();
        if (fileName != null && fileName.toString().toLowerCase(Locale.ROOT).endsWith(".webp")) {
            return true;
        }
        byte[] header = new byte[12];
        try (InputStream stream = Files.newInputStream(path)) {
            int read = stream.read(header);
            if (read >= 12) {
                return header[0] == 'R' && header[1] == 'I' && header[2] == 'F' && header[3] == 'F'
                        && header[8] == 'W' && header[9] == 'E' && header[10] == 'B' && header[11] == 'P';
            }
        } catch (IOException ignored) {
            return false;
        }
        return false;
    }

    // ------------------------------------------------------------------ cache & numeric sanitization

    private Image getCachedThumbnail(String filePath, int reqWidth, int reqHeight) {
        String key = buildCacheKey(filePath, reqWidth, reqHeight);
        SoftReference<Image> ref = thumbnailCache.get(key);
        if (ref == null) {
            return null;
        }
        Image image = ref.get();
        if (image == null || image.isError()) {
            thumbnailCache.remove(key);
            return null;
        }
        return image;
    }

    private void putCachedThumbnail(String filePath, int reqWidth, int reqHeight, Image image) {
        String key = buildCacheKey(filePath, reqWidth, reqHeight);
        thumbnailCache.put(key, new SoftReference<>(image));
    }

    private static String buildCacheKey(String filePath, int reqWidth, int reqHeight) {
        int bucketW = ((reqWidth + 31) / 32) * 32;
        int bucketH = ((reqHeight + 31) / 32) * 32;
        return filePath + "@" + bucketW + "x" + bucketH;
    }

    private static int computeRequestedPixels(double logicalSize) {
        double safe = Double.isFinite(logicalSize) && logicalSize > 0.0 ? logicalSize : TARGET_COLUMN_WIDTH;
        double scaled = clamp(safe * HIDPI_SCALE, MIN_THUMBNAIL_PX, MAX_THUMBNAIL_PX);
        return (int) Math.round(scaled);
    }

    private static double clampLayoutAspectRatio(double ratio) {
        if (!Double.isFinite(ratio) || ratio <= 0.0) {
            return DEFAULT_ASPECT_RATIO;
        }
        return clamp(ratio, MIN_LAYOUT_ASPECT_RATIO, MAX_LAYOUT_ASPECT_RATIO);
    }

    private static double sanitizeViewportWidth(double viewportWidth) {
        if (!Double.isFinite(viewportWidth) || viewportWidth < TARGET_COLUMN_WIDTH) {
            return TARGET_COLUMN_WIDTH;
        }
        return viewportWidth;
    }

    private static double sanitizeSpacing(double spacing) {
        if (!Double.isFinite(spacing) || spacing < 0.0) {
            return 0.0;
        }
        return spacing;
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
