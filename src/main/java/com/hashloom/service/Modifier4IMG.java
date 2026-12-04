package com.hashloom.service;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageTagInfo;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 單圖檢視與手動編輯圖片標籤服務介面。
 */
public interface Modifier4IMG {

    /**
     * 依圖片雜湊值查詢單張圖片基本資訊。
     */
    Optional<ImageInfo> getImageInfo(String imageHash);

    /**
     * 查詢該圖片對應之全部全域標籤與符合／手動編輯狀態。
     */
    List<ImageTagInfo> getTagsForImage(String imageHash);

    /**
     * 手動新增、修改或取消單一標籤（標記 isManual = true，不受後續背景補算覆蓋）。
     */
    void updateManualTag(String imageHash, int tagId, boolean isMatch);

    /**
     * 批次手動更新該圖片的多個標籤狀態（皆標記 isManual = true）。
     */
    void updateManualTags(String imageHash, Map<Integer, Boolean> tagMatchUpdates);
}
