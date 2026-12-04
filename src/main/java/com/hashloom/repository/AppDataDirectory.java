package com.hashloom.repository;

import com.hashloom.util.RuntimePaths;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 解析 Hashloom 本地資料目錄（%LOCALAPPDATA%\Hashloom）。
 * 對齊 PRD「原則 / 非破壞性儲存」：資料庫與 config.json 一律存放於使用者本地目錄，不寫入 Program Files。
 */
public final class AppDataDirectory {

    public static final String APP_DIRECTORY_NAME = RuntimePaths.APP_DIRECTORY_NAME;

    private AppDataDirectory() {
    }

    /**
     * 回傳預設資料目錄：優先使用 %LOCALAPPDATA%，若環境變數缺失則回退為 {user.home}\AppData\Local。
     * 本方法僅計算路徑，不建立任何目錄或檔案。
     */
    public static Path resolveDefault() {
        return RuntimePaths.resolveAppDataDirectory();
    }

    /**
     * 解析並自動建立預設資料目錄（%LOCALAPPDATA%\Hashloom）。
     */
    public static Path ensureDefault() throws IOException {
        return RuntimePaths.ensureAppDataDirectory();
    }
}
