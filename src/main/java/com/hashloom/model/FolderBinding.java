package com.hashloom.model;

import java.util.Objects;

/**
 * 已綁定資料夾與掃描範圍設定 DTO。
 */
public final class FolderBinding {
    private final String folderPath;
    private final ScanScope scanScope;

    public FolderBinding(String folderPath, ScanScope scanScope) {
        this.folderPath = Objects.requireNonNull(folderPath, "folderPath must not be null");
        this.scanScope = Objects.requireNonNull(scanScope, "scanScope must not be null");
    }

    public String getFolderPath() {
        return folderPath;
    }

    public ScanScope getScanScope() {
        return scanScope;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof FolderBinding that)) {
            return false;
        }
        return folderPath.equalsIgnoreCase(that.folderPath) && scanScope == that.scanScope;
    }

    @Override
    public int hashCode() {
        return Objects.hash(folderPath.toLowerCase(), scanScope);
    }

    @Override
    public String toString() {
        return "FolderBinding{folderPath='" + folderPath + "', scanScope=" + scanScope + "}";
    }
}
