package com.hashloom.ui.controller;

import javafx.fxml.FXML;
import javafx.scene.control.Button;

/**
 * 無可用 DirectML GPU、降級為 CPU 推論模式之警告對話框控制器（CPU.fxml）。
 * 依賴邊界：純警告對話框控制器，嚴禁依賴任何 Service、Repository 或 AIStatusState。
 */
public class CPUController {

    @FXML
    private Button confirmButton;

    private Runnable onClose;

    public CPUController() {
    }

    public CPUController(Runnable onClose) {
        this.onClose = onClose;
    }

    public void initializeContext(Runnable onClose) {
        this.onClose = onClose;
    }

    @FXML
    private void handleClose() {
        if (onClose != null) {
            onClose.run();
        }
    }
}
