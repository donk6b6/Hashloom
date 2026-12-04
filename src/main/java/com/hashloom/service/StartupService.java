package com.hashloom.service;

/**
 * 啟動背景增量掃描與斷點續算服務介面（對齊 architecture.md 1.2、3.1.2 與 4.1 [入口 A]）。
 *
 * <p>於非首次啟動（{@code Setting.isFirstTime() == false}）時由 {@code Main} 非同步觸發，
 * 背景掃描已綁定資料夾新增圖片、更新 {@code AIStatusState} 增量提示，並於存在未完成任務時串接 {@link AITaskScheduler} [入口 B]。
 * 前台圖庫空值檢查統一由 {@link Sort#isLibraryEmpty()} 負責（對齊 architecture.md 1.4 #3）。
 */
public interface StartupService {

    /**
     * 非同步執行啟動後背景增量掃描與未完成任務檢查（not yet / need update / 非空圖庫缺漏文字向量標籤）。
     */
    void runStartupScanAsync();
}
