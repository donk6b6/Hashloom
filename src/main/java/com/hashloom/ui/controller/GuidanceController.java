package com.hashloom.ui.controller;

import com.hashloom.service.Setting;
import javafx.fxml.FXML;
import javafx.scene.control.Button;

import java.util.Objects;

/**
 * 首次啟動新手引導畫面控制器（Guidance.fxml）。
 * 依賴邊界：僅依賴 Setting。
 */
public class GuidanceController {

    @FXML
    private Button startButton;

    private Setting settingService;
    private Runnable onGuidanceClosed;
    private boolean completed;

    public GuidanceController() {
    }

    public GuidanceController(Setting settingService, Runnable onGuidanceClosed) {
        this.settingService = Objects.requireNonNull(settingService, "settingService must not be null");
        this.onGuidanceClosed = onGuidanceClosed;
        this.completed = false;
    }

    public void initializeContext(Setting settingService, Runnable onGuidanceClosed) {
        this.settingService = Objects.requireNonNull(settingService, "settingService must not be null");
        this.onGuidanceClosed = onGuidanceClosed;
        this.completed = false;
    }

    @FXML
    private void handleCloseGuidance() {
        completeAndClose();
    }

    /**
     * 關閉新手引導時更新 isFirstTime 為 0，並通知入口切換至 Empty.fxml 或 Sorted.fxml。
     */
    public void completeAndClose() {
        if (completed) {
            return;
        }
        completed = true;
        if (settingService != null) {
            settingService.markFirstTimeCompleted();
        }
        if (onGuidanceClosed != null) {
            onGuidanceClosed.run();
        }
    }
}
