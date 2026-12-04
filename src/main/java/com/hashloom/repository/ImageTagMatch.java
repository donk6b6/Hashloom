package com.hashloom.repository;

import java.util.Objects;

/**
 * 背景 AI 推論產出之單筆圖片／標籤布林比對結果（供 {@link ImageTagRepo#upsertBackgroundBatch} 批次寫入）。
 */
public record ImageTagMatch(String imageHash, int tagId, boolean isMatch) {

    public ImageTagMatch {
        Objects.requireNonNull(imageHash, "imageHash must not be null");
        if (imageHash.isBlank()) {
            throw new IllegalArgumentException("imageHash must not be blank");
        }
    }
}
