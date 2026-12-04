package com.hashloom.model;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * UI 與 Service 共用之圖片基本資訊 DTO（對應 BasicInfo 資料表）。
 * 依 architecture.md 2.1 與 Rule.md 規範保留 dHash 與 pHash 預留欄位，匯入時寫入 null。
 */
public final class ImageInfo {
    private final String imageHash;
    private final String dHash;
    private final String pHash;
    private final String filePath;
    private final LocalDateTime dateCreate;
    private final int length;
    private final int width;
    private final ImageStatus status;

    public ImageInfo(
            String imageHash,
            String filePath,
            LocalDateTime dateCreate,
            int length,
            int width,
            ImageStatus status) {
        this(imageHash, null, null, filePath, dateCreate, length, width, status);
    }

    public ImageInfo(
            String imageHash,
            String dHash,
            String pHash,
            String filePath,
            LocalDateTime dateCreate,
            int length,
            int width,
            ImageStatus status) {
        this.imageHash = Objects.requireNonNull(imageHash, "imageHash must not be null");
        this.dHash = dHash;
        this.pHash = pHash;
        this.filePath = Objects.requireNonNull(filePath, "filePath must not be null");
        this.dateCreate = dateCreate;
        this.length = length;
        this.width = width;
        this.status = Objects.requireNonNull(status, "status must not be null");
    }

    public String getImageHash() {
        return imageHash;
    }

    public String getDHash() {
        return dHash;
    }

    public String getPHash() {
        return pHash;
    }

    public String getFilePath() {
        return filePath;
    }

    public LocalDateTime getDateCreate() {
        return dateCreate;
    }

    public int getLength() {
        return length;
    }

    public int getWidth() {
        return width;
    }

    public ImageStatus getStatus() {
        return status;
    }

    public ImageInfo withStatus(ImageStatus nextStatus) {
        return new ImageInfo(imageHash, dHash, pHash, filePath, dateCreate, length, width, nextStatus);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ImageInfo that)) {
            return false;
        }
        return imageHash.equals(that.imageHash);
    }

    @Override
    public int hashCode() {
        return Objects.hash(imageHash);
    }
}
