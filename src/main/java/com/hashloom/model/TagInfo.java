package com.hashloom.model;

import java.util.Objects;

/**
 * 全域標籤定義 DTO。
 */
public final class TagInfo {
    private final int tagId;
    private final String tagName;
    private final boolean isDefault;

    public TagInfo(int tagId, String tagName, boolean isDefault) {
        this.tagId = tagId;
        this.tagName = Objects.requireNonNull(tagName, "tagName must not be null");
        this.isDefault = isDefault;
    }

    public int getTagId() {
        return tagId;
    }

    public String getTagName() {
        return tagName;
    }

    public boolean isDefault() {
        return isDefault;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof TagInfo that)) {
            return false;
        }
        return tagId == that.tagId;
    }

    @Override
    public int hashCode() {
        return Objects.hash(tagId);
    }

    @Override
    public String toString() {
        return tagName;
    }
}
