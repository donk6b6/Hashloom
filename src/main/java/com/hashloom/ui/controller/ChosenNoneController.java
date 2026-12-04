package com.hashloom.ui.controller;

import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.Label;

/**
 * 選定資料夾無支援格式圖片（chosen_valid = 0）之警告對話框控制器（ChosenNone.fxml）。
 * 依賴邊界：純警告對話框控制器，嚴禁依賴任何 Service、Repository 或 AIStatusState。
 */
public class ChosenNoneController {

    @FXML
    private Label folderPathLabel;

    @FXML
    private Button confirmButton;

    private String initialFolderPath;
    private Runnable onClose;

    public ChosenNoneController() {
    }

    public ChosenNoneController(String folderPath, Runnable onClose) {
        this.initialFolderPath = folderPath;
        this.onClose = onClose;
    }

    @FXML
    private void initialize() {
        if (initialFolderPath != null || onClose != null) {
            applyFolderPathText(initialFolderPath);
        }
    }

    public void initializeContext(String folderPath, Runnable onClose) {
        this.initialFolderPath = folderPath;
        this.onClose = onClose;
        applyFolderPathText(folderPath);
    }

    private void applyFolderPathText(String folderPath) {
        if (folderPathLabel != null) {
            if (folderPath == null || folderPath.isBlank()) {
                folderPathLabel.setText("未指定資料夾路徑");
            } else {
                folderPathLabel.setText("目標路徑：" + folderPath);
            }
        }
    }

    @FXML
    private void handleClose() {
        if (onClose != null) {
            onClose.run();
        }
    }
}
