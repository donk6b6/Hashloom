package com.hashloom.service;

import com.hashloom.state.AIStatusState;

/**
 * 背景 AI 算圖單例排程器介面（對齊 architecture.md 入口 B）。
 */
public interface AITaskScheduler {

    /**
     * 非同步觸發背景算圖排程（具防重入保護；若已在執行中則直接返回）。
     */
    void triggerAsync();

    /**
     * 查詢背景算圖排程是否正在執行中。
     */
    boolean isRunning();

    /**
     * 取得供 UI 監聽之共享狀態物件。
     */
    AIStatusState getStatusState();
}
