package com.hashloom.ui.controller;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ScanScope;
import com.hashloom.model.TagInfo;
import com.hashloom.service.AITaskScheduler;
import com.hashloom.service.ImageImport;
import com.hashloom.service.TagUpdate;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.scene.Cursor;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.RadioButton;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.control.Toggle;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.Window;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 匯入精靈控制器（AddTag.fxml，含 part1 資料夾選擇與 part2 全域標籤新增兩階段，以及獨立管理標籤入口）。
 * 依賴邊界：僅依賴 ImageImport、TagUpdate、AITaskScheduler 及視圖回呼；
 * 嚴禁依賴 Repository、AIStatusState、Sort、Setting 或 ConfigManager。
 */
public class AddTagController {

    @FXML
    private Region headerLeadIcon;

    @FXML
    private Label stepBadgeLabel;

    @FXML
    private Label headerTitleLabel;

    @FXML
    private Label headerSubtitleLabel;

    @FXML
    private VBox part1Pane;

    @FXML
    private TextField folderPathField;

    @FXML
    private Button browseFolderButton;

    @FXML
    private RadioButton currentFolderOnlyRadio;

    @FXML
    private RadioButton includeSubfoldersRadio;

    @FXML
    private HBox importProgressBox;

    @FXML
    private Label importProgressLabel;

    @FXML
    private Button skipToPart2Button;

    @FXML
    private Button part1CancelButton;

    @FXML
    private Button part1ConfirmButton;

    @FXML
    private VBox part2Pane;

    @FXML
    private Label importSummaryLabel;

    @FXML
    private Label existingTagCountLabel;

    @FXML
    private ScrollPane existingTagsScrollPane;

    @FXML
    private FlowPane existingTagsFlowPane;

    @FXML
    private TextField newTagField;

    @FXML
    private Label tagValidationHintLabel;

    @FXML
    private Button part2SkipButton;

    @FXML
    private Button part2ConfirmButton;

    private final ToggleGroup scanScopeGroup = new ToggleGroup();
    private final Set<String> stagedNewTags = new LinkedHashSet<>();

    private ImageImport imageImportService;
    private TagUpdate tagUpdateService;
    private AITaskScheduler aiTaskScheduler;
    private Consumer<String> onShowChosenNone;
    private Runnable onCloseWindow;
    private Runnable onCancelToStandby;
    private Runnable onImportCompletedToStandby;
    private boolean initialOpenDirectlyInPart2;

    private boolean inPart2;
    private boolean standaloneTagMode;
    private boolean importingInProgress;
    private boolean closed;

    public AddTagController() {
    }

    public AddTagController(
            ImageImport imageImportService,
            TagUpdate tagUpdateService,
            AITaskScheduler aiTaskScheduler,
            Consumer<String> onShowChosenNone,
            Runnable onCloseWindow,
            Runnable onCancelToStandby,
            Runnable onImportCompletedToStandby,
            boolean openDirectlyInPart2) {
        this.imageImportService = Objects.requireNonNull(imageImportService, "imageImportService must not be null");
        this.tagUpdateService = Objects.requireNonNull(tagUpdateService, "tagUpdateService must not be null");
        this.aiTaskScheduler = Objects.requireNonNull(aiTaskScheduler, "aiTaskScheduler must not be null");
        this.onShowChosenNone = onShowChosenNone;
        this.onCloseWindow = onCloseWindow;
        this.onCancelToStandby = onCancelToStandby;
        this.onImportCompletedToStandby = onImportCompletedToStandby;
        this.initialOpenDirectlyInPart2 = openDirectlyInPart2;
    }

    @FXML
    private void initialize() {
        currentFolderOnlyRadio.setToggleGroup(scanScopeGroup);
        currentFolderOnlyRadio.setUserData(ScanScope.CURRENT_FOLDER_ONLY);

        includeSubfoldersRadio.setToggleGroup(scanScopeGroup);
        includeSubfoldersRadio.setUserData(ScanScope.INCLUDE_SUBFOLDERS);

        currentFolderOnlyRadio.setSelected(true);

        newTagField.textProperty().addListener((obs, oldVal, newVal) -> updateNewTagHint(newVal));

        if (imageImportService != null && tagUpdateService != null && aiTaskScheduler != null
                && initialOpenDirectlyInPart2) {
            enterStandalonePart2();
        } else {
            showPart1();
        }
    }

    public void initializeContext(
            ImageImport imageImportService,
            TagUpdate tagUpdateService,
            AITaskScheduler aiTaskScheduler,
            Consumer<String> onShowChosenNone,
            Runnable onCloseWindow,
            Runnable onCancelToStandby,
            Runnable onImportCompletedToStandby) {
        initializeContext(
                imageImportService,
                tagUpdateService,
                aiTaskScheduler,
                onShowChosenNone,
                onCloseWindow,
                onCancelToStandby,
                onImportCompletedToStandby,
                false);
    }

    public void initializeContext(
            ImageImport imageImportService,
            TagUpdate tagUpdateService,
            AITaskScheduler aiTaskScheduler,
            Consumer<String> onShowChosenNone,
            Runnable onCloseWindow,
            Runnable onCancelToStandby,
            Runnable onImportCompletedToStandby,
            boolean openDirectlyInPart2) {
        this.imageImportService = Objects.requireNonNull(imageImportService, "imageImportService must not be null");
        this.tagUpdateService = Objects.requireNonNull(tagUpdateService, "tagUpdateService must not be null");
        this.aiTaskScheduler = Objects.requireNonNull(aiTaskScheduler, "aiTaskScheduler must not be null");
        this.onShowChosenNone = onShowChosenNone;
        this.onCloseWindow = onCloseWindow;
        this.onCancelToStandby = onCancelToStandby;
        this.onImportCompletedToStandby = onImportCompletedToStandby;
        this.initialOpenDirectlyInPart2 = openDirectlyInPart2;
        this.closed = false;
        this.importingInProgress = false;

        if (openDirectlyInPart2) {
            enterStandalonePart2();
        } else {
            showPart1();
        }
    }

    @FXML
    private void handleBrowseFolder() {
        if (importingInProgress || closed) {
            return;
        }
        DirectoryChooser directoryChooser = new DirectoryChooser();
        directoryChooser.setTitle("選擇圖片資料夾");
        String currentText = folderPathField.getText();
        if (currentText != null && !currentText.isBlank()) {
            File currentDir = new File(currentText.trim());
            if (currentDir.isDirectory()) {
                directoryChooser.setInitialDirectory(currentDir);
            }
        }

        Window owner = folderPathField.getScene() != null ? folderPathField.getScene().getWindow() : null;
        File selectedDirectory = directoryChooser.showDialog(owner);
        if (selectedDirectory != null) {
            folderPathField.setText(selectedDirectory.getAbsolutePath());
        }
    }

    /**
     * 對齊 architecture.md 3.2.2 [v2 補齊]：略過資料夾選擇，直接進入 AddTag(part2) 管理／新增全域標籤。
     */
    @FXML
    private void handleSkipFolderToPart2() {
        if (importingInProgress || closed) {
            return;
        }
        enterStandalonePart2();
    }

    @FXML
    private void handlePart1Cancel() {
        if (closed || importingInProgress) {
            return;
        }
        closed = true;
        restoreNormalCursor();
        if (onCloseWindow != null) {
            onCloseWindow.run();
        }
        if (onCancelToStandby != null) {
            onCancelToStandby.run();
        }
    }

    /**
     * 對齊 architecture.md 3.3.2：
     * 1. 呼叫 ImageImport.countSupportedImages(...) 計算 chosen_valid
     * 2. chosen_valid = 0 -> 彈出 ChosenNone.fxml 並留於 part1
     * 3. chosen_valid > 0 -> [v2 修正] 以非阻塞 javafx.concurrent.Task 執行單次 ImageImport.importFolder(...)
     */
    @FXML
    private void handlePart1Confirm() {
        if (closed || importingInProgress || imageImportService == null) {
            return;
        }
        String folderPath = folderPathField.getText() == null ? "" : folderPathField.getText().trim();
        ScanScope scanScope = resolveSelectedScanScope();

        int chosenValid = imageImportService.countSupportedImages(folderPath, scanScope);
        if (chosenValid <= 0) {
            if (onShowChosenNone != null) {
                onShowChosenNone.accept(folderPath);
            }
            return;
        }

        setPart1ImportingBusy(true, "正在讀取圖片 EXIF 與計算 SHA-256（共 " + chosenValid + " 張支援圖片）...");

        Task<List<ImageInfo>> importTask = new Task<>() {
            @Override
            protected List<ImageInfo> call() {
                return imageImportService.importFolder(folderPath, scanScope);
            }
        };

        importTask.setOnSucceeded(event -> {
            setPart1ImportingBusy(false, "");
            if (closed) {
                return;
            }
            List<ImageInfo> importedImages = importTask.getValue();
            int newCount = importedImages == null ? 0 : importedImages.size();
            standaloneTagMode = false;
            stagedNewTags.clear();
            loadExistingGlobalTags(newCount, chosenValid, false);
            showPart2();
        });

        importTask.setOnFailed(event -> {
            Throwable ex = importTask.getException();
            String msg = ex != null && ex.getMessage() != null ? ex.getMessage() : "匯入資料夾時發生未預期錯誤";
            setPart1ImportingBusy(false, "匯入失敗：" + msg);
        });

        Thread importThread = new Thread(importTask, "addtag-folder-import-task");
        importThread.setDaemon(true);
        importThread.start();
    }

    /**
     * 純視圖層標籤預覽：將輸入欄中有效的新標籤加入待新增膠囊預覽清單，
     * 實際寫入仍嚴格於點擊 Confirm 時依 3.4 流程觸發（點擊 Skip 則全部捨棄）。
     */
    @FXML
    private void handlePreviewPendingTag() {
        String raw = newTagField.getText();
        updateNewTagHint(raw);
        if (!isCandidateNewTagValid(raw)) {
            return;
        }
        String cleanName = raw.trim();
        stagedNewTags.add(cleanName);
        Label previewChip = new Label("#" + cleanName + " (待新增)");
        previewChip.getStyleClass().addAll("tag-chip", "tag-chip-active");
        existingTagsFlowPane.getChildren().add(previewChip);
        if (existingTagsScrollPane != null) {
            Platform.runLater(() -> {
                existingTagsScrollPane.layout();
                existingTagsScrollPane.setVvalue(1.0);
            });
        }
        newTagField.clear();
        tagValidationHintLabel.setText("已加入待新增標籤「#" + cleanName + "」，點擊確認後正式寫入並觸發背景補算。");
    }

    @FXML
    private void handlePart2Skip() {
        finishPart2(false);
    }

    @FXML
    private void handlePart2Confirm() {
        finishPart2(true);
    }

    /**
     * 處理視窗標題列關閉事件，確保 part1 取消與 part2 關閉皆遵守流程規範。
     */
    public void handleWindowCloseRequest() {
        if (closed || importingInProgress) {
            return;
        }
        if (inPart2) {
            finishPart2(false);
        } else {
            handlePart1Cancel();
        }
    }

    public boolean isImportingInProgress() {
        return importingInProgress;
    }

    private void enterStandalonePart2() {
        standaloneTagMode = true;
        stagedNewTags.clear();
        loadExistingGlobalTags(0, 0, true);
        showPart2();
    }

    private void finishPart2(boolean attemptAddTag) {
        if (closed) {
            return;
        }
        closed = true;
        restoreNormalCursor();

        if (attemptAddTag && tagUpdateService != null) {
            List<String> tagsToCommit = new ArrayList<>(stagedNewTags);
            String rawFieldTag = newTagField.getText();
            if (rawFieldTag != null && !rawFieldTag.isBlank()) {
                tagsToCommit.add(rawFieldTag.trim());
            }
            for (String candidate : tagsToCommit) {
                if (tagUpdateService.isValidNewTag(candidate)) {
                    tagUpdateService.addGlobalTag(candidate);
                }
            }
        }
        stagedNewTags.clear();

        if (onCloseWindow != null) {
            onCloseWindow.run();
        }

        if (onImportCompletedToStandby != null) {
            onImportCompletedToStandby.run();
        }

        // 對齊 architecture.md 3.4 步驟 5：關閉 AddTag(part2) 後非同步觸發 AITaskScheduler [入口 B]
        if (aiTaskScheduler != null) {
            aiTaskScheduler.triggerAsync();
        }
    }

    private void setPart1ImportingBusy(boolean busy, String statusText) {
        this.importingInProgress = busy;
        if (part1ConfirmButton != null) {
            part1ConfirmButton.setDisable(busy);
        }
        if (part1CancelButton != null) {
            part1CancelButton.setDisable(busy);
        }
        if (browseFolderButton != null) {
            browseFolderButton.setDisable(busy);
        }
        if (skipToPart2Button != null) {
            skipToPart2Button.setDisable(busy);
        }
        if (folderPathField != null) {
            folderPathField.setDisable(busy);
        }
        if (currentFolderOnlyRadio != null) {
            currentFolderOnlyRadio.setDisable(busy);
        }
        if (includeSubfoldersRadio != null) {
            includeSubfoldersRadio.setDisable(busy);
        }
        if (importProgressBox != null) {
            boolean showStatus = busy || (statusText != null && !statusText.isBlank());
            importProgressBox.setVisible(showStatus);
            importProgressBox.setManaged(showStatus);
        }
        if (importProgressLabel != null && statusText != null) {
            importProgressLabel.setText(statusText);
        }
        Scene scene = part1Pane != null ? part1Pane.getScene() : null;
        if (scene != null) {
            scene.setCursor(busy ? Cursor.WAIT : Cursor.DEFAULT);
        }
    }

    private void restoreNormalCursor() {
        Scene scene = part1Pane != null ? part1Pane.getScene() : null;
        if (scene != null) {
            scene.setCursor(Cursor.DEFAULT);
        }
    }

    private void showPart1() {
        inPart2 = false;
        standaloneTagMode = false;
        stagedNewTags.clear();
        stepBadgeLabel.setText("STEP 1 / 2");
        headerTitleLabel.setText("匯入資料夾 (Add Folder • Step 1 of 2)");
        if (headerSubtitleLabel != null) {
            headerSubtitleLabel.setText("選擇要管理的資料夾範圍，系統將自動掃描支援格式並建立索引。");
        }
        if (headerLeadIcon != null) {
            headerLeadIcon.setVisible(true);
            headerLeadIcon.setManaged(true);
        }

        setPart1ImportingBusy(false, "");

        part1Pane.setVisible(true);
        part1Pane.setManaged(true);

        part2Pane.setVisible(false);
        part2Pane.setManaged(false);

        if (part1ConfirmButton != null) {
            part1ConfirmButton.setDefaultButton(true);
        }
        if (part1CancelButton != null) {
            part1CancelButton.setCancelButton(true);
        }
        if (part2ConfirmButton != null) {
            part2ConfirmButton.setDefaultButton(false);
        }
        if (part2SkipButton != null) {
            part2SkipButton.setCancelButton(false);
        }
    }

    private void showPart2() {
        inPart2 = true;
        if (standaloneTagMode) {
            stepBadgeLabel.setText("GLOBAL TAGS");
            headerTitleLabel.setText("管理全域標籤 (Manage Global Tags)");
            if (part2SkipButton != null) {
                part2SkipButton.setText("取消 / Cancel");
            }
            if (part2ConfirmButton != null) {
                part2ConfirmButton.setText("確認新增 / Confirm");
            }
        } else {
            stepBadgeLabel.setText("STEP 2 / 2");
            headerTitleLabel.setText("設定全域標籤 (Global Tags • Step 2 of 2)");
            if (part2SkipButton != null) {
                part2SkipButton.setText("不了，先匯入再說 / Skip for now");
            }
            if (part2ConfirmButton != null) {
                part2ConfirmButton.setText("完成並匯入 / Complete & Import");
            }
        }
        if (headerSubtitleLabel != null) {
            headerSubtitleLabel.setText("展示現有全域標籤，可選填新增。新標籤將與圖片向量補算點積，不覆蓋既有與手動編輯之標籤。");
        }
        if (headerLeadIcon != null) {
            headerLeadIcon.setVisible(false);
            headerLeadIcon.setManaged(false);
        }

        part1Pane.setVisible(false);
        part1Pane.setManaged(false);

        part2Pane.setVisible(true);
        part2Pane.setManaged(true);

        if (part1ConfirmButton != null) {
            part1ConfirmButton.setDefaultButton(false);
        }
        if (part1CancelButton != null) {
            part1CancelButton.setCancelButton(false);
        }
        if (part2ConfirmButton != null) {
            part2ConfirmButton.setDefaultButton(true);
        }
        if (part2SkipButton != null) {
            part2SkipButton.setCancelButton(true);
        }

        newTagField.clear();
        updateNewTagHint("");
    }

    private void loadExistingGlobalTags(int newlyImportedCount, int chosenValidCount, boolean standaloneMode) {
        if (standaloneMode) {
            importSummaryLabel.setText("獨立管理標籤模式");
        } else if (newlyImportedCount == chosenValidCount) {
            importSummaryLabel.setText("資料夾內含 " + chosenValidCount + " 張圖片");
        } else {
            importSummaryLabel.setText("資料夾內含 " + chosenValidCount + " 張圖片（新增 " + newlyImportedCount + " 張）");
        }

        List<TagInfo> allTags = tagUpdateService.getAllTags();
        existingTagCountLabel.setText("共 " + allTags.size() + " 個全域標籤");

        existingTagsFlowPane.getChildren().clear();
        if (allTags.isEmpty()) {
            Label emptyLabel = new Label("目前尚無任何全域標籤");
            emptyLabel.getStyleClass().add("label-muted");
            existingTagsFlowPane.getChildren().add(emptyLabel);
            return;
        }

        for (TagInfo tag : allTags) {
            Label chip = new Label("#" + tag.getTagName());
            chip.getStyleClass().add("tag-chip");
            existingTagsFlowPane.getChildren().add(chip);
        }
    }

    private void updateNewTagHint(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            if (stagedNewTags.isEmpty()) {
                tagValidationHintLabel.setText("新增標籤會將已完成（done）之既有圖片標記為 need update，背景補算新標籤特徵。");
            } else {
                tagValidationHintLabel.setText("目前已有 " + stagedNewTags.size() + " 個待新增標籤，點擊確認後一併寫入。");
            }
            return;
        }
        if (tagUpdateService == null) {
            tagValidationHintLabel.setText("");
            return;
        }
        if (isCandidateNewTagValid(rawInput)) {
            tagValidationHintLabel.setText("有效新標籤：確認後將寫入全域標籤，並僅將既有 done 圖片標記為 need update。");
        } else {
            tagValidationHintLabel.setText("此標籤與現有全域標籤或待新增清單重複／無效，確認後將自動略過。");
        }
    }

    private boolean isCandidateNewTagValid(String rawInput) {
        if (tagUpdateService == null || rawInput == null || rawInput.isBlank()) {
            return false;
        }
        String clean = rawInput.trim();
        for (String staged : stagedNewTags) {
            if (staged.toLowerCase(Locale.ROOT).equals(clean.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return tagUpdateService.isValidNewTag(clean);
    }

    private ScanScope resolveSelectedScanScope() {
        Toggle selected = scanScopeGroup.getSelectedToggle();
        if (selected != null && selected.getUserData() instanceof ScanScope scope) {
            return scope;
        }
        return ScanScope.CURRENT_FOLDER_ONLY;
    }
}
