package com.hashloom.service;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.SearchQuery;
import com.hashloom.model.TagInfo;

import java.util.List;

/**
 * 標籤條件篩選服務介面（支援邊算邊用，即時篩選已 done 圖片）。
 */
public interface Search {

    /**
     * 讀取全域標籤清單供篩選畫面勾選。
     */
    List<TagInfo> getAllTags();

    /**
     * 依多條件查詢結構（組內 AND、組間 OR）即時篩選狀態為 done 的圖片。
     */
    List<ImageInfo> searchDoneImages(SearchQuery query);
}
