package com.hashloom.model;

import java.util.Objects;

/**
 * 單張圖片與單一標籤之關聯狀態 DTO（包含是否符合與是否為手動編輯）。
 */
public final class ImageTagInfo {
    private final String imageHash;
    private final int tagId;
    private final String tagName;
    private final boolean isMatch;
    private final boolean isManual;

    public ImageTagInfo(String imageHash, int tagId, String tagName, boolean isMatch, boolean isManual) {
        this.imageHash = Objects.requireNonNull(imageHash, "imageHash must not be null");
        this.tagId = tagId;
        this.tagName = Objects.requireNonNull(tagName, "tagName must not be null");
        this.isMatch = isMatch;
        this.isManual = isManual;
    }

    public String getImageHash() {
        return imageHash;
    }

    public int getTagId() {
        return tagId;
    }

    public String getTagName() {
        return tagName;
    }

    public boolean isMatch() {
        return isMatch;
    }

    public boolean isManual() {
        return isManual;
    }
}
