package com.hashloom.service.impl;

import com.hashloom.model.AppSettings;
import com.hashloom.model.FolderBinding;
import com.hashloom.model.ScanScope;
import com.hashloom.repository.ConfigManager;
import com.hashloom.service.Setting;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 Setting 正式實作（SettingImpl -> ConfigManager）與 Setting 介面契約對齊。
 */
class SettingImplTest {

    @TempDir
    Path tempDir;

    @Test
    void firstTimeLifecycleAndBoundFoldersPersistThroughConfigManager() throws IOException {
        Path cfgDir = tempDir.resolve("config");
        Path folder1 = Files.createDirectories(tempDir.resolve("Artworks"));
        Path folder2 = Files.createDirectories(tempDir.resolve("Photos"));

        ConfigManager configManager = ConfigManager.inDirectory(cfgDir);
        Setting setting = new SettingImpl(configManager);

        // 首次啟動預設為 true、無綁定資料夾
        assertTrue(setting.isFirstTime());
        assertTrue(setting.getBoundFolders().isEmpty());

        // 新手引導完成後更新 isFirstTime = 0
        setting.markFirstTimeCompleted();
        assertFalse(setting.isFirstTime());

        // 模擬設定畫面儲存與重新讀取
        setting.saveSettings(new AppSettings(false, List.of(
                new FolderBinding(folder1.toString(), ScanScope.INCLUDE_SUBFOLDERS),
                new FolderBinding(folder2.toString(), ScanScope.CURRENT_FOLDER_ONLY))));

        // 以新實例驗證磁碟持久化
        Setting reopened = new SettingImpl(ConfigManager.inDirectory(cfgDir));
        AppSettings snapshot = reopened.getSettings();
        assertFalse(snapshot.isFirstTime());
        assertEquals(2, snapshot.getBoundFolders().size());
        assertEquals(reopened.getBoundFolders(), snapshot.getBoundFolders());
        assertEquals(folder1.toRealPath().toString(), snapshot.getBoundFolders().get(0).getFolderPath());
        assertEquals(ScanScope.INCLUDE_SUBFOLDERS, snapshot.getBoundFolders().get(0).getScanScope());
        assertEquals(folder2.toRealPath().toString(), snapshot.getBoundFolders().get(1).getFolderPath());
        assertEquals(ScanScope.CURRENT_FOLDER_ONLY, snapshot.getBoundFolders().get(1).getScanScope());
    }
}
