package com.hashloom.service;

import com.hashloom.model.TagInfo;

import java.util.List;
import java.util.Optional;

/**
 * 全域標籤初始化、檢視與新增服務介面（對齊 architecture.md 1.4 #2、3.1.1 與 3.4）。
 */
public interface TagUpdate {

    /**
     * 啟動時初始化系統預設標籤：若 TagDef 資料表為空，寫入內建預設標籤（IsDefault = 1、TextVector = NULL）。
     */
    void initDefaultTags();

    /**
     * 讀取所有現有全域標籤。
     */
    List<TagInfo> getAllTags();

    /**
     * 檢查輸入的標籤名稱是否有效（去除首尾空白後非空且不與現有全域標籤重複）。
     */
    boolean isValidNewTag(String tagName);

    /**
     * 新增全域標籤（IsDefault = 0、TextVector = NULL），並僅將既有已完成（Status = done）之舊圖標記為 need update。
     * 若標籤無效或重複則略過寫入並回傳 Optional.empty()。
     */
    Optional<TagInfo> addGlobalTag(String tagName);
}
