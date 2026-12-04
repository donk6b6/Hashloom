package com.hashloom.model;

import java.util.Objects;

/**
 * 匯入精靈第一階段（AddTag part1）資料夾圖片驗證結果 DTO。
 */
public final class ImportValidationResult {
    private final String folderPath;
    private final ScanScope scanScope;
    private final int chosenValid;

    public ImportValidationResult(String folderPath, ScanScope scanScope, int chosenValid) {
        this.folderPath = Objects.requireNonNull(folderPath, "folderPath must not be null");
        this.scanScope = Objects.requireNonNull(scanScope, "scanScope must not be null");
        this.chosenValid = Math.max(0, chosenValid);
    }

    public String getFolderPath() {
        return folderPath;
    }

    public ScanScope getScanScope() {
        return scanScope;
    }

    public int getChosenValid() {
        return chosenValid;
    }

    public boolean hasValidImages() {
        return chosenValid > 0;
    }
}
