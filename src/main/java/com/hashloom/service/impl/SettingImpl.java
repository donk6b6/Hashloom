package com.hashloom.service.impl;

import com.hashloom.model.AppSettings;
import com.hashloom.model.FolderBinding;
import com.hashloom.repository.ConfigManager;
import com.hashloom.service.Setting;

import java.util.List;
import java.util.Objects;

/**
 * Setting 服務正式實作（階段 2-1，取代 MockSetting）：透過 ConfigManager 讀寫 %LOCALAPPDATA%\Hashloom\config.json。
 * 對齊 architecture.md 1.2：Setting -> ConfigManager；UI Controller 僅依賴 Setting 介面。
 */
public class SettingImpl implements Setting {

    private final ConfigManager configManager;

    public SettingImpl(ConfigManager configManager) {
        this.configManager = Objects.requireNonNull(configManager, "configManager must not be null");
    }

    @Override
    public boolean isFirstTime() {
        return configManager.isFirstTime();
    }

    @Override
    public void markFirstTimeCompleted() {
        configManager.setFirstTime(false);
    }

    @Override
    public AppSettings getSettings() {
        return configManager.loadSettings();
    }

    @Override
    public List<FolderBinding> getBoundFolders() {
        return configManager.getBoundFolders();
    }

    /**
     * 儲存使用者於設定畫面編輯後之完整設定（isFirstTime 與綁定資料夾清單整批取代，路徑仍正規化去重）。
     */
    @Override
    public void saveSettings(AppSettings settings) {
        Objects.requireNonNull(settings, "settings must not be null");
        configManager.saveSettings(settings);
    }
}
