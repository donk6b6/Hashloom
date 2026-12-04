package com.hashloom.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 應用程式使用者設定 DTO（不包含任何實體檔案存取邏輯）。
 */
public final class AppSettings {
    private final boolean isFirstTime;
    private final List<FolderBinding> boundFolders;

    public AppSettings(boolean isFirstTime, List<FolderBinding> boundFolders) {
        this.isFirstTime = isFirstTime;
        Objects.requireNonNull(boundFolders, "boundFolders must not be null");
        this.boundFolders = Collections.unmodifiableList(new ArrayList<>(boundFolders));
    }

    public boolean isFirstTime() {
        return isFirstTime;
    }

    public List<FolderBinding> getBoundFolders() {
        return boundFolders;
    }
}
