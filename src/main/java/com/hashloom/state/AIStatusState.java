package com.hashloom.state;

import com.hashloom.model.SystemStatus;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import javafx.beans.property.ReadOnlyDoubleProperty;
import javafx.beans.property.ReadOnlyDoubleWrapper;
import javafx.beans.property.ReadOnlyIntegerProperty;
import javafx.beans.property.ReadOnlyIntegerWrapper;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.ReadOnlyStringProperty;
import javafx.beans.property.ReadOnlyStringWrapper;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 跨執行緒共享狀態核心（Shared Status）。
 * 由 AITaskScheduler 與 StartupService 更新，供 SortedController 監聽。
 */
public class AIStatusState {
    public static final String DEFAULT_INCREMENTAL_SCAN_MESSAGE = "偵測到新增圖片，正在背景計算";

    private final ReadOnlyObjectWrapper<SystemStatus> status =
            new ReadOnlyObjectWrapper<>(this, "status", SystemStatus.STAY);
    private final ReadOnlyIntegerWrapper processedCount =
            new ReadOnlyIntegerWrapper(this, "processedCount", 0);
    private final ReadOnlyIntegerWrapper totalCount =
            new ReadOnlyIntegerWrapper(this, "totalCount", 0);
    private final ReadOnlyDoubleWrapper progress =
            new ReadOnlyDoubleWrapper(this, "progress", 0.0);
    private final ReadOnlyBooleanWrapper incrementalScanNoticeVisible =
            new ReadOnlyBooleanWrapper(this, "incrementalScanNoticeVisible", false);
    private final ReadOnlyStringWrapper incrementalScanMessage =
            new ReadOnlyStringWrapper(this, "incrementalScanMessage", "");
    private final ReadOnlyBooleanWrapper warningCpuPending =
            new ReadOnlyBooleanWrapper(this, "warningCpuPending", false);

    private final AtomicBoolean cpuWarningShownThisSession = new AtomicBoolean(false);
    private final Object fallbackLock = new Object();

    public ReadOnlyObjectProperty<SystemStatus> statusProperty() {
        return status.getReadOnlyProperty();
    }

    public SystemStatus getStatus() {
        return status.get();
    }

    public ReadOnlyIntegerProperty processedCountProperty() {
        return processedCount.getReadOnlyProperty();
    }

    public int getProcessedCount() {
        return processedCount.get();
    }

    public ReadOnlyIntegerProperty totalCountProperty() {
        return totalCount.getReadOnlyProperty();
    }

    public int getTotalCount() {
        return totalCount.get();
    }

    public ReadOnlyDoubleProperty progressProperty() {
        return progress.getReadOnlyProperty();
    }

    public double getProgress() {
        return progress.get();
    }

    public ReadOnlyBooleanProperty incrementalScanNoticeVisibleProperty() {
        return incrementalScanNoticeVisible.getReadOnlyProperty();
    }

    public boolean isIncrementalScanNoticeVisible() {
        return incrementalScanNoticeVisible.get();
    }

    public ReadOnlyStringProperty incrementalScanMessageProperty() {
        return incrementalScanMessage.getReadOnlyProperty();
    }

    public String getIncrementalScanMessage() {
        return incrementalScanMessage.get();
    }

    public ReadOnlyBooleanProperty warningCpuPendingProperty() {
        return warningCpuPending.getReadOnlyProperty();
    }

    public boolean isWarningCpuPending() {
        return warningCpuPending.get();
    }

    public boolean hasCpuWarningBeenShownThisSession() {
        return cpuWarningShownThisSession.get();
    }

    /**
     * 進入背景算圖狀態（loading），初始化進度。
     */
    public void setLoading(int total) {
        int safeTotal = Math.max(0, total);
        runOnFxThread(() -> {
            processedCount.set(0);
            totalCount.set(safeTotal);
            progress.set(safeTotal > 0 ? 0.0 : -1.0);
            status.set(SystemStatus.LOADING);
        });
    }

    /**
     * 更新背景算圖進度（不觸發主網格重繪，僅更新進度數值）。
     */
    public void updateProgress(int processed, int total) {
        int safeTotal = Math.max(0, total);
        int safeProcessed = Math.max(0, Math.min(processed, safeTotal));
        double ratio = safeTotal > 0 ? (double) safeProcessed / safeTotal : -1.0;
        runOnFxThread(() -> {
            processedCount.set(safeProcessed);
            totalCount.set(safeTotal);
            progress.set(ratio);
            if (status.get() != SystemStatus.LOADING) {
                status.set(SystemStatus.LOADING);
            }
        });
    }

    /**
     * 顯示啟動背景增量掃描提示。
     */
    public void showIncrementalScanNotice() {
        showIncrementalScanNotice(DEFAULT_INCREMENTAL_SCAN_MESSAGE);
    }

    /**
     * 顯示自訂訊息之背景增量掃描提示。
     */
    public void showIncrementalScanNotice(String message) {
        String safeMessage = (message == null || message.isBlank())
                ? DEFAULT_INCREMENTAL_SCAN_MESSAGE
                : message;
        runOnFxThread(() -> {
            incrementalScanMessage.set(safeMessage);
            incrementalScanNoticeVisible.set(true);
        });
    }

    /**
     * 隱藏背景增量掃描提示。
     */
    public void hideIncrementalScanNotice() {
        runOnFxThread(() -> {
            incrementalScanNoticeVisible.set(false);
            incrementalScanMessage.set("");
        });
    }

    /**
     * 佇列清空回到待機狀態（stay），同時隱藏進度條與增量掃描提示。
     */
    public void setStay() {
        runOnFxThread(() -> {
            processedCount.set(0);
            totalCount.set(0);
            progress.set(0.0);
            incrementalScanNoticeVisible.set(false);
            incrementalScanMessage.set("");
            status.set(SystemStatus.STAY);
        });
    }

    /**
     * 請求觸發 CPU 降級警告；本次軟體啟動期間最多僅會觸發一次。
     *
     * @return 若本次為首次觸發且已設為 pending 則回傳 true；若本次啟動已提示過則回傳 false
     */
    public boolean requestCpuWarningOnce() {
        if (cpuWarningShownThisSession.compareAndSet(false, true)) {
            runOnFxThread(() -> warningCpuPending.set(true));
            return true;
        }
        return false;
    }

    /**
     * 供 SortedController 於彈出 WarningCPU / CPU 視窗後重置 pending 旗標。
     */
    public void acknowledgeCpuWarning() {
        runOnFxThread(() -> warningCpuPending.set(false));
    }

    private void runOnFxThread(Runnable action) {
        try {
            if (Platform.isFxApplicationThread()) {
                action.run();
            } else {
                Platform.runLater(action);
            }
        } catch (IllegalStateException toolkitNotInitialized) {
            synchronized (fallbackLock) {
                action.run();
            }
        }
    }
}
