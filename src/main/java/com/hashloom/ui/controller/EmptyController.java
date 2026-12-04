package com.hashloom.ui.controller;

import javafx.fxml.FXML;
import javafx.scene.control.Button;

/**
 * 資料庫為空時之預設待機畫面控制器（Empty.fxml）。
 * 依賴邊界：嚴禁依賴任何底層 Service，僅透過畫面掛鉤導向 Choose Folder 與 Setting。
 */
public class EmptyController {

    @FXML
    private Button chooseFolderButton;

    @FXML
    private Button settingButton;

    @FXML
    private Button openSettingCenterButton;

    private Runnable onChooseFolder;
    private Runnable onOpenSetting;

    public EmptyController() {
    }

    public EmptyController(Runnable onChooseFolder, Runnable onOpenSetting) {
        this.onChooseFolder = onChooseFolder;
        this.onOpenSetting = onOpenSetting;
    }

    public void initializeNavigation(Runnable onChooseFolder, Runnable onOpenSetting) {
        this.onChooseFolder = onChooseFolder;
        this.onOpenSetting = onOpenSetting;
    }

    @FXML
    private void handleChooseFolder() {
        if (onChooseFolder != null) {
            onChooseFolder.run();
        }
    }

    @FXML
    private void handleOpenSetting() {
        if (onOpenSetting != null) {
            onOpenSetting.run();
        }
    }
}
