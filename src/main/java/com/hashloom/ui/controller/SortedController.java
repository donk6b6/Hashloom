package com.hashloom.ui.controller;

import com.hashloom.model.DisplayTile;
import com.hashloom.model.ImageInfo;
import com.hashloom.model.SortMode;
import com.hashloom.model.SystemStatus;
import com.hashloom.service.DisplayHelper;
import com.hashloom.service.Sort;
import com.hashloom.state.AIStatusState;
import javafx.beans.value.ChangeListener;
import javafx.fxml.FXML;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.MenuButton;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * 圖庫主畫面控制器（Sorted.fxml）。
 * 依賴邊界：僅依賴 Sort、DisplayHelper、AIStatusState；
 * 嚴格遵守「邊算邊用」原則：loading 期間僅更新進度條與增量提示，不重繪主網格，
 * 僅在狀態由 loading 回到 stay 時觸發一次主畫面網格刷新。
 */
public class SortedController {

    private static final double TILE_SPACING = 16.0;
    private static final double DEFAULT_VIEWPORT_WIDTH = 1120.0;
    private static final double RESIZE_THRESHOLD_PX = 24.0;
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    @FXML
    private VBox sidebarPane;

    @FXML
    private Button collapsedBrandButton;

    @FXML
    private Button chooseFolderButton;

    @FXML
    private Button searchButton;

    @FXML
    private Button manageTagsButton;

    @FXML
    private Button settingButton;

    @FXML
    private MenuButton sortMenuButton;

    @FXML
    private ToggleButton equalWidthToggle;

    @FXML
    private ToggleButton equalHeightToggle;

    @FXML
    private ToggleButton dateDescToggle;

    @FXML
    private ToggleButton dateAscToggle;

    @FXML
    private VBox statusBannerBox;

    @FXML
    private Label incrementalNoticeLabel;

    @FXML
    private HBox progressRow;

    @FXML
    private ProgressBar aiProgressBar;

    @FXML
    private Label progressTextLabel;

    @FXML
    private HBox filterBannerBox;

    @FXML
    private Label filterSummaryLabel;

    @FXML
    private Button clearSearchFilterButton;

    @FXML
    private ScrollPane galleryScrollPane;

    @FXML
    private VBox galleryContainer;

    @FXML
    private Region statusDotRegion;

    @FXML
    private Label imageCountLabel;

    @FXML
    private Label selectedInfoLabel;

    @FXML
    private Label systemStatusLabel;

    @FXML
    private Label hardwareModeLabel;

    private final ToggleGroup sortModeGroup = new ToggleGroup();

    private Sort sortService;
    private DisplayHelper displayHelper;
    private AIStatusState aiStatusState;

    // 視窗導覽與彈窗掛鉤（不直接依賴其他 Controller 或 Service）
    private Runnable onChooseFolder;
    private Runnable onManageTags;
    private Runnable onOpenSearch;
    private Runnable onOpenSetting;
    private Consumer<ImageInfo> onOpenImageModifier;
    private Runnable onShowCpuWarning;

    private SortMode currentSortMode = SortMode.DATE_DESC;
    private boolean sidebarExpanded;
    private boolean searchFilterActive;
    private List<ImageInfo> filteredSourceImages = List.of();
    private List<String> filteredImageHashes;
    private String activeFilterSummary = "";
    private List<ImageInfo> displayedImages = List.of();
    private ImageInfo selectedImage;
    private VBox selectedTileNode;
    private double lastLayoutWidth = DEFAULT_VIEWPORT_WIDTH;
    private boolean listenersBound;

    private final ChangeListener<SystemStatus> statusListener = this::handleStatusChanged;
    private final ChangeListener<Number> progressListener = (obs, oldVal, newVal) -> updateProgressIndicators();
    private final ChangeListener<Boolean> incrementalVisibleListener = (obs, oldVal, newVal) -> updateStatusBanner();
    private final ChangeListener<String> incrementalMessageListener = (obs, oldVal, newVal) -> updateStatusBanner();
    private final ChangeListener<Boolean> warningCpuListener = this::handleWarningCpuChanged;

    public SortedController() {
    }

    public SortedController(
            Sort sortService,
            DisplayHelper displayHelper,
            AIStatusState aiStatusState,
            Runnable onChooseFolder,
            Runnable onManageTags,
            Runnable onOpenSearch,
            Runnable onOpenSetting,
            Consumer<ImageInfo> onOpenImageModifier,
            Runnable onShowCpuWarning) {
        this.sortService = Objects.requireNonNull(sortService, "sortService must not be null");
        this.displayHelper = Objects.requireNonNull(displayHelper, "displayHelper must not be null");
        this.aiStatusState = Objects.requireNonNull(aiStatusState, "aiStatusState must not be null");
        this.onChooseFolder = onChooseFolder;
        this.onManageTags = onManageTags;
        this.onOpenSearch = onOpenSearch;
        this.onOpenSetting = onOpenSetting;
        this.onOpenImageModifier = onOpenImageModifier;
        this.onShowCpuWarning = onShowCpuWarning;
    }

    @FXML
    private void initialize() {
        equalWidthToggle.setToggleGroup(sortModeGroup);
        equalWidthToggle.setUserData(SortMode.EQUAL_WIDTH);

        equalHeightToggle.setToggleGroup(sortModeGroup);
        equalHeightToggle.setUserData(SortMode.EQUAL_HEIGHT);

        dateDescToggle.setToggleGroup(sortModeGroup);
        dateDescToggle.setUserData(SortMode.DATE_DESC);

        dateAscToggle.setToggleGroup(sortModeGroup);
        dateAscToggle.setUserData(SortMode.DATE_ASC);

        dateDescToggle.setSelected(true);
        updateSortMenuText(SortMode.DATE_DESC);
        applySidebarState(false);

        sortModeGroup.selectedToggleProperty().addListener((obs, oldToggle, newToggle) -> {
            if (newToggle == null) {
                if (oldToggle != null) {
                    oldToggle.setSelected(true);
                }
                return;
            }
            SortMode nextMode = (SortMode) newToggle.getUserData();
            if (nextMode != null) {
                updateSortMenuText(nextMode);
                if (nextMode != currentSortMode) {
                    currentSortMode = nextMode;
                    refreshGrid();
                }
            }
        });

        galleryScrollPane.viewportBoundsProperty().addListener((obs, oldBounds, newBounds) -> {
            if (newBounds == null || newBounds.getWidth() <= 0) {
                return;
            }
            double nextWidth = Math.max(300.0, newBounds.getWidth() - 40.0);
            if (Math.abs(nextWidth - lastLayoutWidth) >= RESIZE_THRESHOLD_PX) {
                lastLayoutWidth = nextWidth;
                if (sortService != null && displayHelper != null && !displayedImages.isEmpty()) {
                    renderTiles(displayedImages);
                }
            }
        });

        // 對齊 architecture.md 4.2 步驟 5.2 [v2 修正]：於 initialize() 主動檢查 isWarningCpuPending()、綁定進度監聽並載入初始網格
        if (sortService != null && displayHelper != null && aiStatusState != null) {
            activateBoundServices();
        } else if (aiStatusState != null && aiStatusState.isWarningCpuPending()) {
            triggerCpuWarningHook();
        }
    }

    public void initializeContext(
            Sort sortService,
            DisplayHelper displayHelper,
            AIStatusState aiStatusState,
            Runnable onChooseFolder,
            Runnable onOpenSearch,
            Runnable onOpenSetting,
            Consumer<ImageInfo> onOpenImageModifier,
            Runnable onShowCpuWarning) {
        initializeContext(
                sortService,
                displayHelper,
                aiStatusState,
                onChooseFolder,
                null,
                onOpenSearch,
                onOpenSetting,
                onOpenImageModifier,
                onShowCpuWarning);
    }

    public void initializeContext(
            Sort sortService,
            DisplayHelper displayHelper,
            AIStatusState aiStatusState,
            Runnable onChooseFolder,
            Runnable onManageTags,
            Runnable onOpenSearch,
            Runnable onOpenSetting,
            Consumer<ImageInfo> onOpenImageModifier,
            Runnable onShowCpuWarning) {
        dispose();

        this.sortService = Objects.requireNonNull(sortService, "sortService must not be null");
        this.displayHelper = Objects.requireNonNull(displayHelper, "displayHelper must not be null");
        this.aiStatusState = Objects.requireNonNull(aiStatusState, "aiStatusState must not be null");
        this.onChooseFolder = onChooseFolder;
        this.onManageTags = onManageTags;
        this.onOpenSearch = onOpenSearch;
        this.onOpenSetting = onOpenSetting;
        this.onOpenImageModifier = onOpenImageModifier;
        this.onShowCpuWarning = onShowCpuWarning;

        activateBoundServices();
    }

    private void activateBoundServices() {
        this.searchFilterActive = false;
        this.filteredSourceImages = List.of();
        this.filteredImageHashes = null;
        this.activeFilterSummary = "";

        if (hardwareModeLabel != null) {
            hardwareModeLabel.setText(aiStatusState.hasCpuWarningBeenShownThisSession()
                    ? "CPU Mode (Fallback • micro-batch 4)"
                    : "GPU Mode (DirectML • micro-batch 32)");
        }

        bindStatusListeners();
        syncInitialStatusState();
        updateFilterBanner();
        refreshGrid();
    }

    /**
     * 解除 AIStatusState 監聽器並取消尚未完成之非同步縮圖回填，避免畫面切換後重複觸發。
     */
    public void dispose() {
        if (displayHelper != null) {
            displayHelper.cancelPendingLoads();
        }
        if (listenersBound && aiStatusState != null) {
            aiStatusState.statusProperty().removeListener(statusListener);
            aiStatusState.progressProperty().removeListener(progressListener);
            aiStatusState.processedCountProperty().removeListener(progressListener);
            aiStatusState.totalCountProperty().removeListener(progressListener);
            aiStatusState.incrementalScanNoticeVisibleProperty().removeListener(incrementalVisibleListener);
            aiStatusState.incrementalScanMessageProperty().removeListener(incrementalMessageListener);
            aiStatusState.warningCpuPendingProperty().removeListener(warningCpuListener);
            listenersBound = false;
        }
    }

    /**
     * 重新向 Sort 讀取排序後圖片並透過 DisplayHelper 重繪主畫面網格。
     * 若目前處於 Search 篩選狀態，則僅針對篩選結果進行排序與顯示。
     */
    public void refreshGrid() {
        if (sortService == null || displayHelper == null) {
            return;
        }
        List<ImageInfo> sorted;
        if (searchFilterActive) {
            sorted = filteredImageHashes != null
                    ? sortService.getSortedImagesByHashes(filteredImageHashes, currentSortMode)
                    : sortService.sortImages(filteredSourceImages, currentSortMode);
        } else {
            sorted = sortService.getSortedImages(currentSortMode);
        }
        displayedImages = sorted;
        if (searchFilterActive) {
            updateFilterBanner();
        }
        renderTiles(sorted);
    }

    /**
     * 接收 Search 視窗透過回呼傳回之篩選結果並於主畫面呈現。
     */
    public void applySearchResults(List<ImageInfo> matchedImages, String filterSummary) {
        this.searchFilterActive = true;
        this.filteredImageHashes = null;
        this.filteredSourceImages = matchedImages == null ? List.of() : new ArrayList<>(matchedImages);
        this.activeFilterSummary = filterSummary == null ? "" : filterSummary.trim();
        updateFilterBanner();
        refreshGrid();
    }

    /**
     * 供 Main 於背景算圖佇列清空（loading -> stay）前同步更新當前生效篩選清單，使後續單次 refreshGrid 一併呈現新算完圖片。
     */
    public void syncFilteredImagesBeforeRefresh(List<ImageInfo> matchedImages) {
        if (!searchFilterActive || filteredImageHashes != null) {
            return;
        }
        this.filteredSourceImages = matchedImages == null ? List.of() : new ArrayList<>(matchedImages);
    }

    /**
     * 接收指定 ImageHash 集合之篩選結果，透過 {@link Sort#getSortedImagesByHashes} 查詢並排序呈現。
     */
    public void applySearchResultsByHashes(Collection<String> imageHashes, String filterSummary) {
        this.searchFilterActive = true;
        this.filteredSourceImages = List.of();
        this.filteredImageHashes = imageHashes == null ? List.of() : new ArrayList<>(imageHashes);
        this.activeFilterSummary = filterSummary == null ? "" : filterSummary.trim();
        updateFilterBanner();
        refreshGrid();
    }

    /**
     * 清除 Search 篩選狀態並回到全部圖片顯示。
     */
    public void clearSearchFilter() {
        this.searchFilterActive = false;
        this.filteredSourceImages = List.of();
        this.filteredImageHashes = null;
        this.activeFilterSummary = "";
        updateFilterBanner();
        refreshGrid();
    }

    public boolean isSearchFilterActive() {
        return searchFilterActive;
    }

    public SortMode getCurrentSortMode() {
        return currentSortMode;
    }

    public ImageInfo getSelectedImage() {
        return selectedImage;
    }

    @FXML
    private void handleToggleSidebar() {
        applySidebarState(!sidebarExpanded);
    }

    @FXML
    private void handleChooseFolder() {
        if (onChooseFolder != null) {
            onChooseFolder.run();
        }
    }

    @FXML
    private void handleOpenManageTags() {
        if (onManageTags != null) {
            onManageTags.run();
        }
    }

    @FXML
    private void handleOpenSearch() {
        if (onOpenSearch != null) {
            onOpenSearch.run();
        }
    }

    @FXML
    private void handleOpenSetting() {
        if (onOpenSetting != null) {
            onOpenSetting.run();
        }
    }

    @FXML
    private void handleClearSearchFilter() {
        clearSearchFilter();
    }

    private void applySidebarState(boolean expanded) {
        this.sidebarExpanded = expanded;
        if (sidebarPane != null) {
            sidebarPane.setVisible(expanded);
            sidebarPane.setManaged(expanded);
        }
        if (collapsedBrandButton != null) {
            collapsedBrandButton.setVisible(!expanded);
            collapsedBrandButton.setManaged(!expanded);
        }
    }

    private void updateSortMenuText(SortMode mode) {
        if (sortMenuButton == null || mode == null) {
            return;
        }
        String text = switch (mode) {
            case DATE_DESC -> "Date Descending";
            case DATE_ASC -> "Date Ascending";
            case EQUAL_WIDTH -> "Equal Width";
            case EQUAL_HEIGHT -> "Equal Height";
        };
        sortMenuButton.setText(text);
    }

    private void updateFilterBanner() {
        if (filterBannerBox == null || filterSummaryLabel == null) {
            return;
        }
        filterBannerBox.setVisible(searchFilterActive);
        filterBannerBox.setManaged(searchFilterActive);
        if (searchFilterActive) {
            String summary = activeFilterSummary.isEmpty() ? "全部已算完（done）圖片" : activeFilterSummary;
            int filteredCount = filteredImageHashes != null
                    ? displayedImages.size()
                    : filteredSourceImages.size();
            filterSummaryLabel.setText(summary + "（共 " + filteredCount + " 張）");
            if (searchButton != null) {
                searchButton.setText(summary);
            }
        } else {
            filterSummaryLabel.setText("");
            if (searchButton != null) {
                searchButton.setText("Search tags...");
            }
        }
    }

    private void bindStatusListeners() {
        if (listenersBound || aiStatusState == null) {
            return;
        }
        aiStatusState.statusProperty().addListener(statusListener);
        aiStatusState.progressProperty().addListener(progressListener);
        aiStatusState.processedCountProperty().addListener(progressListener);
        aiStatusState.totalCountProperty().addListener(progressListener);
        aiStatusState.incrementalScanNoticeVisibleProperty().addListener(incrementalVisibleListener);
        aiStatusState.incrementalScanMessageProperty().addListener(incrementalMessageListener);
        aiStatusState.warningCpuPendingProperty().addListener(warningCpuListener);
        listenersBound = true;
    }

    private void syncInitialStatusState() {
        updateStatusBanner();
        updateProgressIndicators();
        updateSystemStatusFooter(aiStatusState.getStatus());
        if (aiStatusState.isWarningCpuPending()) {
            triggerCpuWarningHook();
        }
    }

    private void handleStatusChanged(
            javafx.beans.value.ObservableValue<? extends SystemStatus> obs,
            SystemStatus oldStatus,
            SystemStatus newStatus) {
        updateStatusBanner();
        updateProgressIndicators();
        updateSystemStatusFooter(newStatus);

        // 嚴格遵守「邊算邊用」規則：僅在狀態由 loading 回到 stay 時觸發一次主畫面網格刷新
        if (oldStatus == SystemStatus.LOADING && newStatus == SystemStatus.STAY) {
            refreshGrid();
        }
    }

    private void handleWarningCpuChanged(
            javafx.beans.value.ObservableValue<? extends Boolean> obs,
            Boolean oldVal,
            Boolean newVal) {
        if (Boolean.TRUE.equals(newVal)) {
            triggerCpuWarningHook();
        }
    }

    private void triggerCpuWarningHook() {
        if (aiStatusState != null) {
            aiStatusState.acknowledgeCpuWarning();
        }
        if (hardwareModeLabel != null) {
            hardwareModeLabel.setText("CPU Mode (Fallback • micro-batch 4)");
        }
        if (onShowCpuWarning != null) {
            onShowCpuWarning.run();
        }
    }

    private void updateStatusBanner() {
        if (aiStatusState == null) {
            return;
        }
        boolean isLoading = aiStatusState.getStatus() == SystemStatus.LOADING;
        boolean showNotice = aiStatusState.isIncrementalScanNoticeVisible();

        progressRow.setVisible(isLoading);
        progressRow.setManaged(isLoading);

        incrementalNoticeLabel.setText(aiStatusState.getIncrementalScanMessage());
        incrementalNoticeLabel.setVisible(showNotice);
        incrementalNoticeLabel.setManaged(showNotice);

        boolean showBanner = isLoading || showNotice;
        statusBannerBox.setVisible(showBanner);
        statusBannerBox.setManaged(showBanner);
    }

    private void updateProgressIndicators() {
        if (aiStatusState == null) {
            return;
        }
        double progressValue = aiStatusState.getProgress();
        int processed = aiStatusState.getProcessedCount();
        int total = aiStatusState.getTotalCount();

        aiProgressBar.setProgress(progressValue);
        if (total > 0) {
            int percent = (int) Math.round(Math.max(0.0, Math.min(1.0, progressValue)) * 100.0);
            progressTextLabel.setText("計算中: " + processed + " / " + total + " (" + percent + "%)");
        } else {
            progressTextLabel.setText("背景計算中...");
        }
    }

    private void updateSystemStatusFooter(SystemStatus status) {
        SystemStatus safeStatus = status == null ? SystemStatus.STAY : status;
        systemStatusLabel.setText("狀態：" + safeStatus.getValue());
        if (statusDotRegion != null) {
            statusDotRegion.getStyleClass().removeAll("status-dot-stay", "status-dot-loading");
            statusDotRegion.getStyleClass().add(
                    safeStatus == SystemStatus.LOADING ? "status-dot-loading" : "status-dot-stay");
        }
    }

    private void renderTiles(List<ImageInfo> images) {
        if (displayHelper != null) {
            displayHelper.cancelPendingLoads();
        }
        galleryContainer.getChildren().clear();
        selectedTileNode = null;

        imageCountLabel.setText(searchFilterActive
                ? "篩選結果：共 " + images.size() + " 張圖片"
                : "共 " + images.size() + " 張圖片");

        if (images.isEmpty()) {
            selectedImage = null;
            selectedInfoLabel.setText("未選取圖片");
            Label emptyLabel = new Label(searchFilterActive
                    ? "沒有符合篩選條件的已算完（done）圖片"
                    : "目前沒有可顯示的圖片");
            emptyLabel.getStyleClass().add("label-muted");
            galleryContainer.getChildren().add(emptyLabel);
            return;
        }

        double viewportWidth = resolveViewportWidth();
        List<DisplayTile> tiles = displayHelper.calculateLayout(images, currentSortMode, viewportWidth, TILE_SPACING);

        Map<Integer, List<DisplayTile>> rowsByIndex = new TreeMap<>();
        for (DisplayTile tile : tiles) {
            rowsByIndex.computeIfAbsent(tile.getRowIndex(), key -> new ArrayList<>()).add(tile);
        }

        boolean selectionPreserved = false;
        for (List<DisplayTile> rowTiles : rowsByIndex.values()) {
            rowTiles.sort(Comparator.comparingInt(DisplayTile::getColumnIndex));
            HBox rowBox = new HBox(TILE_SPACING);
            rowBox.setAlignment(Pos.TOP_LEFT);
            for (DisplayTile tile : rowTiles) {
                VBox tileCard = buildTileCard(tile);
                if (selectedImage != null && selectedImage.equals(tile.getImageInfo())) {
                    applySelection(tileCard, tile.getImageInfo());
                    selectionPreserved = true;
                }
                rowBox.getChildren().add(tileCard);
            }
            galleryContainer.getChildren().add(rowBox);
        }

        if (!selectionPreserved) {
            selectedImage = null;
            selectedInfoLabel.setText("未選取圖片");
        }
    }

    private VBox buildTileCard(DisplayTile tile) {
        ImageInfo info = tile.getImageInfo();
        double width = Math.max(100.0, tile.getDisplayWidth());
        double height = Math.max(100.0, tile.getDisplayHeight());

        VBox card = new VBox();
        card.getStyleClass().add("image-tile");
        card.setPrefWidth(width);
        card.setMinWidth(width);
        card.setMaxWidth(width);
        card.setPrefHeight(height);
        card.setMinHeight(height);
        card.setMaxHeight(height);
        card.setPadding(new Insets(8.0));

        // 縮圖預覽區：由 DisplayHelper 負責非同步解碼縮放、狀態角標與失效路徑錯誤佔位防呆
        StackPane previewArea = new StackPane();
        previewArea.getStyleClass().add("tile-preview");
        VBox.setVgrow(previewArea, Priority.ALWAYS);

        boolean systemLoading = aiStatusState != null && aiStatusState.getStatus() == SystemStatus.LOADING;
        displayHelper.bindThumbnail(previewArea, tile, systemLoading);

        card.getChildren().add(previewArea);

        String dateText = info.getDateCreate() == null ? "-" : DATE_FORMATTER.format(info.getDateCreate());
        Tooltip tooltip = new Tooltip(extractFileName(info.getFilePath())
                + " (" + extractExtension(info.getFilePath()) + ")\n"
                + info.getWidth() + " × " + info.getLength() + " px • " + dateText);
        Tooltip.install(card, tooltip);

        card.setOnMouseClicked(event -> {
            if (event.getButton() != MouseButton.PRIMARY) {
                return;
            }
            applySelection(card, info);
            if (event.getClickCount() == 2 && onOpenImageModifier != null) {
                onOpenImageModifier.accept(info);
            }
        });

        return card;
    }

    private void applySelection(VBox tileCard, ImageInfo info) {
        if (selectedTileNode != null) {
            selectedTileNode.getStyleClass().remove("image-tile-selected");
        }
        selectedTileNode = tileCard;
        selectedImage = info;
        if (!tileCard.getStyleClass().contains("image-tile-selected")) {
            tileCard.getStyleClass().add("image-tile-selected");
        }
        selectedInfoLabel.setText("已選取：" + extractFileName(info.getFilePath())
                + " (" + info.getWidth() + "x" + info.getLength() + ")");
    }

    private double resolveViewportWidth() {
        if (galleryScrollPane != null
                && galleryScrollPane.getViewportBounds() != null
                && galleryScrollPane.getViewportBounds().getWidth() > 0) {
            return Math.max(300.0, galleryScrollPane.getViewportBounds().getWidth() - 40.0);
        }
        return lastLayoutWidth;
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
        return name.substring(dotIndex + 1).toUpperCase();
    }
}
