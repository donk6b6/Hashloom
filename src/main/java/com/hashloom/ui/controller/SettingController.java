package com.hashloom.ui.controller;

import com.hashloom.model.AppSettings;
import com.hashloom.model.FolderBinding;
import com.hashloom.model.ScanScope;
import com.hashloom.service.Setting;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;

import java.util.ArrayList;
import java.util.Objects;

/**
 * 系統設定畫面控制器（Setting.fxml）。
 * 依賴邊界：僅依賴 Setting。
 */
public class SettingController {

    @FXML
    private CheckBox firstTimeCheckBox;

    @FXML
    private Label firstTimeStateLabel;

    @FXML
    private Label folderCountLabel;

    @FXML
    private ListView<FolderBinding> boundFoldersListView;

    @FXML
    private Button toggleScopeButton;

    @FXML
    private Button removeFolderButton;

    @FXML
    private Label feedbackLabel;

    private Setting settingService;
    private Runnable onClose;
    private final ObservableList<FolderBinding> folderItems = FXCollections.observableArrayList();

    public SettingController() {
    }

    public SettingController(Setting settingService, Runnable onClose) {
        this.settingService = Objects.requireNonNull(settingService, "settingService must not be null");
        this.onClose = onClose;
    }

    @FXML
    private void initialize() {
        boundFoldersListView.setItems(folderItems);
        boundFoldersListView.setPlaceholder(new Label("目前尚未綁定任何資料夾"));
        boundFoldersListView.setCellFactory(listView -> new ListCell<>() {
            @Override
            protected void updateItem(FolderBinding item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setText(null);
                } else {
                    setText(item.getFolderPath() + "   [" + formatScope(item.getScanScope()) + "]");
                }
            }
        });

        firstTimeCheckBox.selectedProperty().addListener((obs, oldVal, newVal) -> updateFirstTimeLabel(newVal));
        boundFoldersListView.getSelectionModel().selectedItemProperty().addListener(
                (obs, oldVal, newVal) -> updateFolderActionButtons());
        updateFolderActionButtons();

        if (settingService != null) {
            loadSettingsFromService();
        }
    }

    public void initializeContext(Setting settingService, Runnable onClose) {
        this.settingService = Objects.requireNonNull(settingService, "settingService must not be null");
        this.onClose = onClose;
        loadSettingsFromService();
    }

    public void loadSettingsFromService() {
        if (settingService == null) {
            return;
        }
        AppSettings settings = settingService.getSettings();
        firstTimeCheckBox.setSelected(settings.isFirstTime());
        updateFirstTimeLabel(settings.isFirstTime());
        folderItems.setAll(settings.getBoundFolders());
        updateFolderSummary();
        updateFolderActionButtons();
        feedbackLabel.setText("");
    }

    @FXML
    private void handleToggleSelectedScope() {
        int selectedIndex = boundFoldersListView.getSelectionModel().getSelectedIndex();
        if (selectedIndex < 0 || selectedIndex >= folderItems.size()) {
            return;
        }
        FolderBinding current = folderItems.get(selectedIndex);
        ScanScope nextScope = current.getScanScope() == ScanScope.INCLUDE_SUBFOLDERS
                ? ScanScope.CURRENT_FOLDER_ONLY
                : ScanScope.INCLUDE_SUBFOLDERS;
        folderItems.set(selectedIndex, new FolderBinding(current.getFolderPath(), nextScope));
        boundFoldersListView.getSelectionModel().select(selectedIndex);
        feedbackLabel.setText("已修改掃描範圍（尚未儲存）");
    }

    @FXML
    private void handleRemoveSelectedFolder() {
        int selectedIndex = boundFoldersListView.getSelectionModel().getSelectedIndex();
        if (selectedIndex < 0 || selectedIndex >= folderItems.size()) {
            return;
        }
        folderItems.remove(selectedIndex);
        updateFolderSummary();
        updateFolderActionButtons();
        feedbackLabel.setText("已移除資料夾（尚未儲存）");
    }

    @FXML
    private void handleReloadSettings() {
        loadSettingsFromService();
        feedbackLabel.setText("已重新載入設定");
    }

    @FXML
    private void handleSaveSettings() {
        if (settingService == null) {
            return;
        }
        AppSettings updated = new AppSettings(
                firstTimeCheckBox.isSelected(),
                new ArrayList<>(folderItems));
        settingService.saveSettings(updated);
        feedbackLabel.setText("設定已儲存");
    }

    @FXML
    private void handleClose() {
        if (onClose != null) {
            onClose.run();
        }
    }

    private void updateFirstTimeLabel(boolean isFirstTime) {
        firstTimeStateLabel.setText(isFirstTime
                ? "目前狀態：isFirstTime = 1（下次啟動將顯示 Guidance）"
                : "目前狀態：isFirstTime = 0（下次啟動將直接進入主畫面並執行背景掃描）");
    }

    private void updateFolderSummary() {
        folderCountLabel.setText(folderItems.size() + " 個資料夾");
    }

    private void updateFolderActionButtons() {
        boolean hasSelection = boundFoldersListView.getSelectionModel().getSelectedItem() != null;
        toggleScopeButton.setDisable(!hasSelection);
        removeFolderButton.setDisable(!hasSelection);
    }

    private String formatScope(ScanScope scanScope) {
        return scanScope == ScanScope.INCLUDE_SUBFOLDERS ? "含所有子資料夾" : "僅當前資料夾";
    }
}
