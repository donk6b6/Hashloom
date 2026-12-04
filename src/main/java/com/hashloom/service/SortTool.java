package com.hashloom.service;

import com.hashloom.model.DisplayTile;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.SortMode;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 排序演算法與排版計算輔助工具（對齊 architecture.md 1.2：無外部依賴）。
 *
 * <p>支援四種排序與排版模式：
 * <ul>
 *   <li>{@link SortMode#EQUAL_WIDTH}：等寬排序與等寬瀑布／網格高度計算。</li>
 *   <li>{@link SortMode#EQUAL_HEIGHT}：等高排序與等高流式換行寬度計算。</li>
 *   <li>{@link SortMode#DATE_DESC}：建立日期遞減排序與均勻卡片網格排版。</li>
 *   <li>{@link SortMode#DATE_ASC}：建立日期遞增排序與均勻卡片網格排版。</li>
 * </ul>
 * 針對 Width 或 Length 為異常值（{@code <= 0}）之紀錄提供安全防呆（預設寬高比 1.0），避免除零或 NaN／Infinity 例外。
 */
public class SortTool {

    public static final double DEFAULT_ASPECT_RATIO = 1.0;
    public static final double MIN_LAYOUT_ASPECT_RATIO = 0.25;
    public static final double MAX_LAYOUT_ASPECT_RATIO = 4.0;

    public static final double TARGET_COLUMN_WIDTH = 220.0;
    public static final double TARGET_ROW_HEIGHT = 190.0;
    public static final double DATE_TILE_HEIGHT = 180.0;
    public static final double MIN_TILE_WIDTH = 100.0;
    public static final double MIN_TILE_HEIGHT = 100.0;
    public static final double MAX_TILE_HEIGHT = 420.0;

    /**
     * 安全計算單張圖片寬高比（width / length）。
     * 當 imageInfo 為 null，或 width / length <= 0 時，安全回退為 {@value #DEFAULT_ASPECT_RATIO}，避免除零。
     */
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

    /**
     * 依指定排序模式對圖片清單進行排序（不修改傳入清單）。
     */
    public List<ImageInfo> sort(List<ImageInfo> images, SortMode sortMode) {
        if (images == null || images.isEmpty()) {
            return List.of();
        }
        List<ImageInfo> sorted = new ArrayList<>(images.size());
        for (ImageInfo image : images) {
            if (image != null) {
                sorted.add(image);
            }
        }
        if (sorted.isEmpty()) {
            return List.of();
        }

        SortMode effectiveMode = sortMode == null ? SortMode.DATE_DESC : sortMode;
        Comparator<ImageInfo> comparator = buildComparator(effectiveMode);
        sorted.sort(comparator);
        return sorted;
    }

    /**
     * 依排序模式、可視寬度與間距計算各圖片之縮圖排版尺寸與行列座標。
     */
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

    private Comparator<ImageInfo> buildComparator(SortMode mode) {
        Comparator<ImageInfo> dateDescTieBreaker = Comparator.comparing(
                ImageInfo::getDateCreate,
                Comparator.nullsLast(Comparator.reverseOrder()));
        Comparator<ImageInfo> hashTieBreaker = Comparator.comparing(
                ImageInfo::getImageHash,
                Comparator.nullsLast(String::compareTo));

        return switch (mode) {
            case DATE_DESC -> dateDescTieBreaker.thenComparing(hashTieBreaker);
            case DATE_ASC -> Comparator.comparing(
                            ImageInfo::getDateCreate,
                            Comparator.nullsLast(LocalDateTime::compareTo))
                    .thenComparing(hashTieBreaker);
            case EQUAL_WIDTH -> Comparator.comparingDouble(this::calculateAspectRatio)
                    .thenComparing(dateDescTieBreaker)
                    .thenComparing(hashTieBreaker);
            case EQUAL_HEIGHT -> Comparator.comparingDouble((ImageInfo img) -> 1.0 / calculateAspectRatio(img))
                    .thenComparing(dateDescTieBreaker)
                    .thenComparing(hashTieBreaker);
        };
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
