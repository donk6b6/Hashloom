package com.hashloom.model;

import java.util.Objects;

/**
 * 主畫面縮圖網格排版結果 DTO（由 DisplayHelper 計算並提供給 SortedController 顯示）。
 */
public final class DisplayTile {
    private final ImageInfo imageInfo;
    private final double displayWidth;
    private final double displayHeight;
    private final int rowIndex;
    private final int columnIndex;

    public DisplayTile(
            ImageInfo imageInfo,
            double displayWidth,
            double displayHeight,
            int rowIndex,
            int columnIndex) {
        this.imageInfo = Objects.requireNonNull(imageInfo, "imageInfo must not be null");
        this.displayWidth = displayWidth;
        this.displayHeight = displayHeight;
        this.rowIndex = rowIndex;
        this.columnIndex = columnIndex;
    }

    public ImageInfo getImageInfo() {
        return imageInfo;
    }

    public double getDisplayWidth() {
        return displayWidth;
    }

    public double getDisplayHeight() {
        return displayHeight;
    }

    public int getRowIndex() {
        return rowIndex;
    }

    public int getColumnIndex() {
        return columnIndex;
    }
}
