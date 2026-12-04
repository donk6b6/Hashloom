package com.hashloom.ui.controller;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageTagInfo;
import com.hashloom.service.Modifier4IMG;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.image.ImageView;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 單圖檢視與手動編輯圖片標籤視窗控制器（Modifier4IMG.fxml）。
 * 依賴邊界：僅依賴 Modifier4IMG Service；
 * 嚴禁依賴 Repository、TagUpdate、Search 或 AIStatusState。
 */
public class Modifier4IMGController {

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    @FXML
    private Label headerStatusBadge;

    @FXML
    private Label zoomPercentLabel;

    @FXML
    private StackPane imagePreviewPane;

    @FXML
    private VBox previewGraphicBox;

    @FXML
    private Label previewExtLabel;

    @FXML
    private Label previewDimensionLabel;

    @FXML
    private Label fileNameLabel;

    @FXML
    private Label filePathLabel;

    @FXML
    private Label dateCreateLabel;

    @FXML
    private Label statusDetailLabel;

    @FXML
    private Label imageHashLabel;

    @FXML
    private Label activeTagCountLabel;

    @FXML
    private FlowPane activeTagsFlowPane;

    @FXML
    private Label availableTagCountLabel;

    @FXML
    private TextField tagFilterField;

    @FXML
    private FlowPane allTagsFlowPane;

    @FXML
    private Label editStatusLabel;

    @FXML
    private Button resetButton;

    @FXML
    private Button saveButton;

    @FXML
    private Button closeButton;

    @FXML
    private Button copyImageButton;

    @FXML
    private Button openFileLocationButton;

    private Modifier4IMG modifierService;
    private String targetImageHash;
    private Runnable onSaved;
    private Runnable onClose;

    private final ImageView previewImageView = new ImageView();
    private final AtomicLong previewLoadGeneration = new AtomicLong(0L);
    private String loadedPreviewPath;
    private double previewZoomFactor = 1.0;
    private List<ImageTagInfo> loadedTags = List.of();
    private final Map<Integer, Boolean> initialMatchByTagId = new LinkedHashMap<>();
    private final Map<Integer, Boolean> draftMatchByTagId = new LinkedHashMap<>();

    public Modifier4IMGController() {
    }

    public Modifier4IMGController(
            Modifier4IMG modifierService,
            String imageHash,
            Runnable onSaved,
            Runnable onClose) {
        this.modifierService = Objects.requireNonNull(modifierService, "modifierService must not be null");
        this.targetImageHash = Objects.requireNonNull(imageHash, "imageHash must not be null");
        this.onSaved = onSaved;
        this.onClose = onClose;
    }

    @FXML
    private void initialize() {
        tagFilterField.textProperty().addListener((obs, oldVal, newVal) -> renderAllTags());
        setupPreviewCanvas();

        if (modifierService != null && targetImageHash != null) {
            applyPreviewZoom(1.0);
            tagFilterField.clear();
            loadImageAndTags();
        }
    }

    public void initializeContext(
            Modifier4IMG modifierService,
            String imageHash,
            Runnable onSaved,
            Runnable onClose) {
        this.modifierService = Objects.requireNonNull(modifierService, "modifierService must not be null");
        this.targetImageHash = Objects.requireNonNull(imageHash, "imageHash must not be null");
        this.onSaved = onSaved;
        this.onClose = onClose;
        this.loadedPreviewPath = null;

        applyPreviewZoom(1.0);
        tagFilterField.clear();
        loadImageAndTags();
    }

    private void setupPreviewCanvas() {
        if (imagePreviewPane == null) {
            return;
        }
        Rectangle clip = new Rectangle();
        clip.widthProperty().bind(imagePreviewPane.widthProperty());
        clip.heightProperty().bind(imagePreviewPane.heightProperty());
        imagePreviewPane.setClip(clip);

        previewImageView.setPreserveRatio(true);
        previewImageView.setSmooth(true);
        previewImageView.setVisible(false);
        previewImageView.setManaged(false);
        previewImageView.fitWidthProperty().bind(imagePreviewPane.widthProperty().subtract(24.0));
        previewImageView.fitHeightProperty().bind(imagePreviewPane.heightProperty().subtract(24.0));
        if (!imagePreviewPane.getChildren().contains(previewImageView)) {
            imagePreviewPane.getChildren().add(0, previewImageView);
        }
    }

    @FXML
    private void handleZoomIn() {
        applyPreviewZoom(Math.min(1.6, previewZoomFactor + 0.15));
    }

    @FXML
    private void handleZoomOut() {
        applyPreviewZoom(Math.max(0.6, previewZoomFactor - 0.15));
    }

    @FXML
    private void handleZoomReset() {
        applyPreviewZoom(1.0);
    }

    @FXML
    private void handleQuickApplyTypedTag() {
        String raw = stripHashPrefix(tagFilterField.getText());
        if (raw.isEmpty()) {
            return;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        ImageTagInfo matched = null;
        for (ImageTagInfo tag : loadedTags) {
            if (tag.getTagName().equalsIgnoreCase(raw)) {
                matched = tag;
                break;
            }
            if (matched == null && tag.getTagName().toLowerCase(Locale.ROOT).contains(lower)) {
                matched = tag;
            }
        }
        if (matched != null) {
            draftMatchByTagId.put(matched.getTagId(), true);
            tagFilterField.clear();
            renderTagViews();
            updateEditStatus(null);
        }
    }

    @FXML
    private void handleResetChanges() {
        draftMatchByTagId.clear();
        draftMatchByTagId.putAll(initialMatchByTagId);
        renderTagViews();
        updateEditStatus("已還原未儲存的變更");
    }

    @FXML
    private void handleSaveChanges() {
        if (modifierService == null || targetImageHash == null) {
            return;
        }
        Map<Integer, Boolean> changedUpdates = collectPendingChanges();
        if (changedUpdates.isEmpty()) {
            updateEditStatus("沒有需要儲存的標籤變更");
            return;
        }
        modifierService.updateManualTags(targetImageHash, changedUpdates);
        loadImageAndTags();
        editStatusLabel.setText("已儲存 " + changedUpdates.size() + " 項手動標籤變更（已標記為手動編輯）");
        if (onSaved != null) {
            onSaved.run();
        }
    }

    @FXML
    private void handleClose() {
        if (onClose != null) {
            onClose.run();
        }
    }

    /**
     * 依 Rule.md 規範僅保留 UI 按鈕，點擊不執行任何系統操作（不呼叫系統剪貼簿）。
     */
    @FXML
    private void handleCopyImagePlaceholder() {
        // 刻意留空：不執行系統剪貼簿操作
    }

    /**
     * 依 Rule.md 規範僅保留 UI 按鈕，點擊不執行任何系統操作（不開啟檔案總管）。
     */
    @FXML
    private void handleOpenFileLocationPlaceholder() {
        // 刻意留空：不執行檔案總管開啟操作
    }

    private void applyPreviewZoom(double nextZoom) {
        this.previewZoomFactor = nextZoom;
        if (zoomPercentLabel != null) {
            int pct = (int) Math.round(nextZoom * 100.0);
            zoomPercentLabel.setText(pct + "%");
        }
        if (previewGraphicBox != null) {
            previewGraphicBox.setScaleX(nextZoom);
            previewGraphicBox.setScaleY(nextZoom);
        }
        previewImageView.setScaleX(nextZoom);
        previewImageView.setScaleY(nextZoom);
    }

    private void loadImageAndTags() {
        Optional<ImageInfo> imageOpt = modifierService.getImageInfo(targetImageHash);
        if (imageOpt.isPresent()) {
            renderImagePreview(imageOpt.get());
        } else {
            renderMissingImageState();
        }

        loadedTags = new ArrayList<>(modifierService.getTagsForImage(targetImageHash));
        initialMatchByTagId.clear();
        draftMatchByTagId.clear();
        for (ImageTagInfo tag : loadedTags) {
            initialMatchByTagId.put(tag.getTagId(), tag.isMatch());
            draftMatchByTagId.put(tag.getTagId(), tag.isMatch());
        }

        availableTagCountLabel.setText("共 " + loadedTags.size() + " 個標籤");
        renderTagViews();
        updateEditStatus(null);
    }

    private void renderImagePreview(ImageInfo info) {
        String fileName = extractFileName(info.getFilePath());
        String ext = extractExtension(info.getFilePath());
        String statusText = info.getStatus().getValue();
        String dateText = info.getDateCreate() == null ? "-" : DATE_FORMATTER.format(info.getDateCreate());

        headerStatusBadge.setText(statusText);
        previewExtLabel.setText(ext);
        previewDimensionLabel.setText(info.getWidth() + " × " + info.getLength() + " px");
        fileNameLabel.setText(fileName);
        filePathLabel.setText(info.getFilePath());
        dateCreateLabel.setText("建立日期：" + dateText);
        statusDetailLabel.setText("狀態：" + statusText);
        imageHashLabel.setText("Hash：" + info.getImageHash());

        String nextPath = info.getFilePath();
        if (Objects.equals(loadedPreviewPath, nextPath) && previewImageView.getImage() != null) {
            return;
        }
        loadedPreviewPath = nextPath;
        showFallbackPlaceholder();

        long generation = previewLoadGeneration.incrementAndGet();
        FxPreviewImageLoader.loadAsync(nextPath, 960, 720, decodedImage -> {
            if (previewLoadGeneration.get() != generation) {
                return;
            }
            if (decodedImage != null) {
                previewImageView.setImage(decodedImage);
                previewImageView.setVisible(true);
                previewImageView.setManaged(true);
                if (previewGraphicBox != null) {
                    previewGraphicBox.setVisible(false);
                    previewGraphicBox.setManaged(false);
                }
            } else {
                showFallbackPlaceholder();
            }
        });
    }

    private void renderMissingImageState() {
        previewLoadGeneration.incrementAndGet();
        loadedPreviewPath = null;
        showFallbackPlaceholder();

        headerStatusBadge.setText("N/A");
        previewExtLabel.setText("N/A");
        previewDimensionLabel.setText("找不到圖片資訊");
        fileNameLabel.setText("無法載入目標圖片");
        filePathLabel.setText("-");
        dateCreateLabel.setText("建立日期：-");
        statusDetailLabel.setText("狀態：-");
        imageHashLabel.setText("Hash：" + targetImageHash);
    }

    private void showFallbackPlaceholder() {
        previewImageView.setImage(null);
        previewImageView.setVisible(false);
        previewImageView.setManaged(false);
        if (previewGraphicBox != null) {
            previewGraphicBox.setVisible(true);
            previewGraphicBox.setManaged(true);
        }
    }

    private void renderTagViews() {
        renderActiveTags();
        renderAllTags();
        refreshActionButtons();
    }

    private void renderActiveTags() {
        activeTagsFlowPane.getChildren().clear();

        int activeCount = 0;
        for (ImageTagInfo tag : loadedTags) {
            boolean isMatched = Boolean.TRUE.equals(draftMatchByTagId.get(tag.getTagId()));
            if (!isMatched) {
                continue;
            }
            activeCount++;
            boolean isDirty = isTagModified(tag.getTagId());
            String suffix = isDirty ? " *" : "";

            Button activeChip = new Button("#" + tag.getTagName() + suffix + "  ×");
            activeChip.getStyleClass().add("tag-chip-removable");
            if (tag.isManual() || isDirty) {
                activeChip.getStyleClass().add("tag-chip-manual");
            }
            activeChip.setOnAction(event -> {
                draftMatchByTagId.put(tag.getTagId(), false);
                renderTagViews();
                updateEditStatus(null);
            });
            activeTagsFlowPane.getChildren().add(activeChip);
        }

        activeTagCountLabel.setText(activeCount + " 個標籤");
        if (activeCount == 0) {
            Label noneLabel = new Label("目前尚未套用任何標籤");
            noneLabel.getStyleClass().add("label-muted");
            activeTagsFlowPane.getChildren().add(noneLabel);
        }
    }

    private void renderAllTags() {
        allTagsFlowPane.getChildren().clear();

        String keyword = stripHashPrefix(tagFilterField.getText()).toLowerCase(Locale.ROOT);

        int shownCount = 0;
        for (ImageTagInfo tag : loadedTags) {
            if (!keyword.isEmpty() && !tag.getTagName().toLowerCase(Locale.ROOT).contains(keyword)) {
                continue;
            }
            shownCount++;
            boolean isMatched = Boolean.TRUE.equals(draftMatchByTagId.get(tag.getTagId()));
            boolean isDirty = isTagModified(tag.getTagId());

            String labelText = tag.getTagName();
            if (isDirty) {
                labelText += " *";
            } else if (tag.isManual()) {
                labelText += " (手動)";
            }

            ToggleButton chipButton = new ToggleButton(labelText);
            Label hashGraphic = new Label("#");
            hashGraphic.getStyleClass().add("chip-hash-prefix");
            chipButton.setGraphic(hashGraphic);
            chipButton.setGraphicTextGap(1.0);
            chipButton.setSelected(isMatched);
            applyChipStyle(chipButton, isMatched, tag.isManual() || isDirty);

            chipButton.setOnAction(event -> {
                draftMatchByTagId.put(tag.getTagId(), chipButton.isSelected());
                renderTagViews();
                updateEditStatus(null);
            });
            allTagsFlowPane.getChildren().add(chipButton);
        }

        if (shownCount == 0) {
            Label emptyLabel = new Label(loadedTags.isEmpty() ? "目前沒有可用的全域標籤" : "找不到符合關鍵字的標籤");
            emptyLabel.getStyleClass().add("label-muted");
            allTagsFlowPane.getChildren().add(emptyLabel);
        }
    }

    private void applyChipStyle(ToggleButton chipButton, boolean selected, boolean manualHighlight) {
        chipButton.getStyleClass().removeAll("tag-chip", "tag-chip-active", "tag-chip-manual");
        chipButton.getStyleClass().add("tag-chip");
        if (selected) {
            chipButton.getStyleClass().add("tag-chip-active");
        }
        if (manualHighlight) {
            chipButton.getStyleClass().add("tag-chip-manual");
        }
    }

    private void refreshActionButtons() {
        boolean hasChanges = !collectPendingChanges().isEmpty();
        saveButton.setDisable(!hasChanges);
        resetButton.setDisable(!hasChanges);
    }

    private void updateEditStatus(String customMessage) {
        if (customMessage != null && !customMessage.isBlank()) {
            editStatusLabel.setText(customMessage);
            return;
        }
        int pendingCount = collectPendingChanges().size();
        if (pendingCount == 0) {
            editStatusLabel.setText("尚未修改標籤");
        } else {
            editStatusLabel.setText("已變更 " + pendingCount + " 項標籤（請點擊儲存變更）");
        }
    }

    private Map<Integer, Boolean> collectPendingChanges() {
        Map<Integer, Boolean> changes = new LinkedHashMap<>();
        for (Map.Entry<Integer, Boolean> entry : draftMatchByTagId.entrySet()) {
            Integer tagId = entry.getKey();
            Boolean draftVal = entry.getValue();
            Boolean initialVal = initialMatchByTagId.get(tagId);
            if (!Objects.equals(draftVal, initialVal)) {
                changes.put(tagId, Boolean.TRUE.equals(draftVal));
            }
        }
        return changes;
    }

    private boolean isTagModified(int tagId) {
        return !Objects.equals(draftMatchByTagId.get(tagId), initialMatchByTagId.get(tagId));
    }

    private String stripHashPrefix(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        while (trimmed.startsWith("#")) {
            trimmed = trimmed.substring(1).trim();
        }
        return trimmed;
    }

    private String extractFileName(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return "unnamed";
        }
        int lastSlash = Math.max(filePath.lastIndexOf('\\'), filePath.lastIndexOf('/'));
        return lastSlash >= 0 ? filePath.substring(lastSlash + 1) : filePath;
    }

    private String extractExtension(String filePath) {
        String name = extractFileName(filePath);
        int dotIndex = name.lastIndexOf('.');
        if (dotIndex < 0 || dotIndex == name.length() - 1) {
            return "IMG";
        }
        return name.substring(dotIndex + 1).toUpperCase(Locale.ROOT);
    }
}
