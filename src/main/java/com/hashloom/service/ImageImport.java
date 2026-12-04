package com.hashloom.service;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImportValidationResult;
import com.hashloom.model.ScanScope;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * 資料夾選擇驗證與圖片匯入服務介面（對齊 architecture.md 1.2、3.3.2 與 4.1）。
 */
public interface ImageImport {

    /**
     * 計算指定資料夾與掃描範圍內支援格式（JPEG / JPG / PNG / WEBP / JFIF，不分大小寫）圖片總數 chosen_valid。
     */
    int countSupportedImages(String folderPath, ScanScope scanScope);

    /**
     * 依布林掃描範圍旗標計算支援格式圖片總數 chosen_valid。
     */
    default int countSupportedImages(String folderPath, boolean includeSubfolders) {
        return countSupportedImages(
                folderPath,
                includeSubfolders ? ScanScope.INCLUDE_SUBFOLDERS : ScanScope.CURRENT_FOLDER_ONLY);
    }

    /**
     * 依 Path 與布林掃描範圍旗標計算支援格式圖片總數 chosen_valid。
     */
    default int countSupportedImages(Path folderPath, boolean includeSubfolders) {
        return countSupportedImages(folderPath == null ? "" : folderPath.toString(), includeSubfolders);
    }

    /**
     * 驗證選定資料夾與掃描範圍內之支援格式圖片數（chosen_valid）。
     */
    default ImportValidationResult validateFolder(String folderPath, ScanScope scanScope) {
        String safePath = folderPath == null ? "" : folderPath.trim();
        ScanScope safeScope = scanScope == null ? ScanScope.CURRENT_FOLDER_ONLY : scanScope;
        int chosenValid = countSupportedImages(safePath, safeScope);
        return new ImportValidationResult(safePath, safeScope, chosenValid);
    }

    /**
     * 匯入指定資料夾內之支援格式圖片（先過濾既有 FilePath，再以 INSERT OR IGNORE 去重寫入 not yet、dHash/pHash = null），
     * 並以路徑正規化去重規則寫入 ConfigManager（重選舊資料夾不重置既有 done 圖片）。
     */
    List<ImageInfo> importFolder(String folderPath, ScanScope scanScope);

    /**
     * 依布林掃描範圍旗標匯入指定資料夾並更新 ConfigManager。
     */
    default List<ImageInfo> importFolder(String folderPath, boolean includeSubfolders) {
        return importFolder(
                folderPath,
                includeSubfolders ? ScanScope.INCLUDE_SUBFOLDERS : ScanScope.CURRENT_FOLDER_ONLY);
    }

    /**
     * 依 Path 與布林掃描範圍旗標匯入指定資料夾並更新 ConfigManager。
     */
    default List<ImageInfo> importFolder(Path folderPath, boolean includeSubfolders) {
        return importFolder(folderPath == null ? "" : folderPath.toString(), includeSubfolders);
    }

    /**
     * 啟動增量掃描專用：僅將指定新增圖片路徑清單以 INSERT OR IGNORE 寫入 BasicInfoRepo（Status = not yet），
     * 不重複修改 ConfigManager（對齊 architecture.md 4.1 步驟 4.2）。
     */
    List<ImageInfo> importFiles(List<String> filePaths);

    /**
     * 啟動增量掃描專用（Path 清單版本）：僅執行去重解析並寫入 BasicInfoRepo，不修改 ConfigManager。
     */
    default List<ImageInfo> importPaths(List<Path> files) {
        if (files == null || files.isEmpty()) {
            return List.of();
        }
        List<String> pathStrings = files.stream()
                .filter(Objects::nonNull)
                .map(Path::toString)
                .toList();
        return importFiles(pathStrings);
    }
}
