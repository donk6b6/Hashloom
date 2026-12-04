package com.hashloom.service;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.SortMode;

import java.util.Collection;
import java.util.List;

/**
 * 圖庫圖片查詢、空值檢查與排序服務介面（對齊 architecture.md 1.2、1.4 #3 與 3.2.1）。
 */
public interface Sort {

    /**
     * 查詢圖庫資料庫是否為空（對齊 architecture.md 1.4 #3：前台透過 Sort.isLibraryEmpty() 查詢 BasicInfoRepo）。
     */
    boolean isLibraryEmpty();

    /**
     * 相容別名：轉呼叫 {@link #isLibraryEmpty()}。
     */
    default boolean isDatabaseEmpty() {
        return isLibraryEmpty();
    }

    /**
     * 取得全部圖片並依指定排序模式排序。
     */
    List<ImageInfo> getSortedImages(SortMode sortMode);

    /**
     * 依指定 ImageHash 集合查詢圖片並依排序模式排序（對齊 architecture.md 1.2 篩選結果排序職責）。
     */
    List<ImageInfo> getSortedImagesByHashes(Collection<String> imageHashes, SortMode sortMode);

    /**
     * 對指定圖片清單（例如篩選後結果）依排序模式執行排序。
     */
    List<ImageInfo> sortImages(List<ImageInfo> images, SortMode sortMode);
}
