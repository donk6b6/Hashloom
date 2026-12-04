package com.hashloom.service;

import com.hashloom.model.AppSettings;
import com.hashloom.model.FolderBinding;

import java.util.List;

/**
 * 系統設定與首次啟動狀態服務介面。
 */
public interface Setting {

    /**
     * 查詢是否為首次啟動（對應 isFirstTime = 1）。
     */
    boolean isFirstTime();

    /**
     * 標記首次啟動新手引導已完成（更新 isFirstTime = 0）。
     */
    void markFirstTimeCompleted();

    /**
     * 取得完整應用程式設定快照。
     */
    AppSettings getSettings();

    /**
     * 取得已綁定資料夾與掃描範圍清單。
     */
    List<FolderBinding> getBoundFolders();

    /**
     * 儲存應用程式設定。
     */
    void saveSettings(AppSettings settings);
}
