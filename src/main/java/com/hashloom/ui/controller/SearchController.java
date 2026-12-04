package com.hashloom.ui.controller;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.SearchCondition;
import com.hashloom.model.SearchQuery;
import com.hashloom.model.TagInfo;
import com.hashloom.service.Search;
import javafx.fxml.FXML;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.ToggleButton;
import javafx.scene.image.ImageView;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * 標籤條件篩選視窗控制器（Search.fxml）。
 * 依賴邊界：僅依賴 Search Service 與結果回傳回呼；
 * 不依賴 Repository、AIStatusState、Sort、TagUpdate 或 Modifier4IMG。
 */
public class SearchController {

    @FXML
    private Button addConditionButton;

    @FXML
    private ScrollPane conditionsScrollPane;

    @FXML
    private VBox conditionsContainer;

    @FXML
    private Label queryPreviewLabel;

    @FXML
    private Label resultFeedbackLabel;

    @FXML
    private FlowPane matchedPreviewFlowPane;

    @FXML
    private Label searchStatusFooterLabel;

    @FXML
    private Button clearFilterButton;

    @FXML
    private Button applySearchButton;

    @FXML
    private Button closeButton;

    private Search searchService;
    private BiConsumer<List<ImageInfo>, String> onSearchResults;
    private Runnable onClearSearch;
    private Runnable onClose;

    private List<TagInfo> availableTags = List.of();
    private final List<ConditionGroupDraft> conditionGroups = new ArrayList<>();
    private final AtomicLong previewRenderGeneration = new AtomicLong(0L);
    private SearchQuery lastExecutedQuery;

    public SearchController() {
    }

    public SearchController(
            Search searchService,
            BiConsumer<List<ImageInfo>, String> onSearchResults,
            Runnable onClearSearch,
            Runnable onClose) {
        this.searchService = Objects.requireNonNull(searchService, "searchService must not be null");
        this.onSearchResults = onSearchResults;
        this.onClearSearch = onClearSearch;
        this.onClose = onClose;
    }

    @FXML
    private void initialize() {
        if (searchService != null) {
            resetAndLoadSearchContext();
        }
    }

    public void initializeContext(
            Search searchService,
            BiConsumer<List<ImageInfo>, String> onSearchResults,
            Runnable onClearSearch,
            Runnable onClose) {
        this.searchService = Objects.requireNonNull(searchService, "searchService must not be null");
        this.onSearchResults = onSearchResults;
        this.onClearSearch = onClearSearch;
        this.onClose = onClose;
        resetAndLoadSearchContext();
    }

    private void resetAndLoadSearchContext() {
        lastExecutedQuery = null;
        conditionGroups.clear();
        conditionGroups.add(new ConditionGroupDraft());
        resultFeedbackLabel.setText("點選各條件組內標籤（組內 AND、組間 OR），按下「執行篩選」即時檢索");

        refreshAvailableTags();
        renderMatchedPreview(List.of(), false);
    }

    public SearchQuery getLastExecutedQuery() {
        return lastExecutedQuery;
    }

    /**
     * 供外部於背景算圖完成回到 stay 時同步更新篩選預覽區。
     */
    public void refreshMatchedPreview(List<ImageInfo> matchedImages) {
        List<ImageInfo> safeMatches = matchedImages == null ? List.of() : matchedImages;
        resultFeedbackLabel.setText("篩選結果：共 " + safeMatches.size() + " 張符合條件");
        if (searchStatusFooterLabel != null) {
            searchStatusFooterLabel.setText("篩選狀態: stay • " + safeMatches.size() + " images displayed");
        }
        renderMatchedPreview(safeMatches, true);
    }

    /**
     * 重新向 Search Service 載入全域標籤清單，保留目前已點選之有效標籤條件。
     */
    public void refreshAvailableTags() {
        if (searchService == null) {
            return;
        }
        availableTags = new ArrayList<>(searchService.getAllTags());
        Set<Integer> validTagIds = new LinkedHashSet<>();
        for (TagInfo tag : availableTags) {
            validTagIds.add(tag.getTagId());
        }
        for (ConditionGroupDraft draft : conditionGroups) {
            draft.selectedTagIds.retainAll(validTagIds);
        }
        if (conditionGroups.isEmpty()) {
            conditionGroups.add(new ConditionGroupDraft());
        }
        renderConditionGroups();
    }

    @FXML
    private void handleAddConditionGroup() {
        conditionGroups.add(new ConditionGroupDraft());
        renderConditionGroups();
    }

    @FXML
    private void handleApplySearch() {
        if (searchService == null) {
            return;
        }
        long startNano = System.nanoTime();
        SearchQuery query = buildSearchQuery();
        this.lastExecutedQuery = query;
        List<ImageInfo> matchedImages = searchService.searchDoneImages(query);
        double elapsedSeconds = (System.nanoTime() - startNano) / 1_000_000_000.0;
        String summary = buildQuerySummary();

        String elapsedText = String.format(Locale.ROOT, "%.2f", elapsedSeconds);
        resultFeedbackLabel.setText("篩選結果：共 " + matchedImages.size() + " 張符合條件 • 篩選耗時 " + elapsedText + " 秒");
        if (searchStatusFooterLabel != null) {
            searchStatusFooterLabel.setText("篩選狀態: stay • " + matchedImages.size() + " images displayed");
        }
        renderMatchedPreview(matchedImages, true);

        if (onSearchResults != null) {
            onSearchResults.accept(matchedImages, summary);
        }
    }

    @FXML
    private void handleClearFilter() {
        lastExecutedQuery = null;
        conditionGroups.clear();
        conditionGroups.add(new ConditionGroupDraft());
        resultFeedbackLabel.setText("已清除篩選");
        if (searchStatusFooterLabel != null) {
            searchStatusFooterLabel.setText("篩選狀態: stay • 已清除篩選條件");
        }
        renderConditionGroups();
        renderMatchedPreview(List.of(), false);
        if (onClearSearch != null) {
            onClearSearch.run();
        }
    }

    @FXML
    private void handleClose() {
        if (onClose != null) {
            onClose.run();
        }
    }

    private SearchQuery buildSearchQuery() {
        List<SearchCondition> conditions = new ArrayList<>();
        for (ConditionGroupDraft draft : conditionGroups) {
            if (!draft.selectedTagIds.isEmpty()) {
                conditions.add(new SearchCondition(new ArrayList<>(draft.selectedTagIds)));
            }
        }
        return conditions.isEmpty() ? SearchQuery.empty() : new SearchQuery(conditions);
    }

    private void renderConditionGroups() {
        conditionsContainer.getChildren().clear();

        if (availableTags.isEmpty()) {
            Label emptyLabel = new Label("目前沒有可用的全域標籤");
            emptyLabel.getStyleClass().add("label-muted");
            conditionsContainer.getChildren().add(emptyLabel);
            updateQueryPreview();
            return;
        }

        for (int index = 0; index < conditionGroups.size(); index += 2) {
            if (index > 0) {
                conditionsContainer.getChildren().add(buildOrRowDivider());
            }

            HBox pairRow = new HBox(8.0);
            pairRow.setAlignment(Pos.CENTER_LEFT);

            VBox leftCard = buildConditionCard(index, conditionGroups.get(index));
            HBox.setHgrow(leftCard, Priority.ALWAYS);
            leftCard.setMaxWidth(Double.MAX_VALUE);
            pairRow.getChildren().add(leftCard);

            if (index + 1 < conditionGroups.size()) {
                pairRow.getChildren().add(buildInlineOrConnector());
                VBox rightCard = buildConditionCard(index + 1, conditionGroups.get(index + 1));
                HBox.setHgrow(rightCard, Priority.ALWAYS);
                rightCard.setMaxWidth(Double.MAX_VALUE);
                pairRow.getChildren().add(rightCard);
            }

            conditionsContainer.getChildren().add(pairRow);
        }
        updateQueryPreview();
    }

    private HBox buildInlineOrConnector() {
        HBox connector = new HBox(0.0);
        connector.setAlignment(Pos.CENTER);
        connector.setMinWidth(Region.USE_PREF_SIZE);
        Region lineLeft = new Region();
        lineLeft.getStyleClass().add("or-connector-line");
        Label orBadge = new Label("OR");
        orBadge.getStyleClass().add("or-badge");
        orBadge.setMinWidth(Region.USE_PREF_SIZE);
        Region lineRight = new Region();
        lineRight.getStyleClass().add("or-connector-line");
        connector.getChildren().addAll(lineLeft, orBadge, lineRight);
        return connector;
    }

    private HBox buildOrRowDivider() {
        HBox dividerRow = new HBox(8.0);
        dividerRow.setAlignment(Pos.CENTER);
        dividerRow.setMinWidth(Region.USE_PREF_SIZE);
        Region lineLeft = new Region();
        lineLeft.getStyleClass().add("or-connector-line");
        Label orBadge = new Label("OR");
        orBadge.getStyleClass().add("or-badge");
        orBadge.setMinWidth(Region.USE_PREF_SIZE);
        Region lineRight = new Region();
        lineRight.getStyleClass().add("or-connector-line");
        dividerRow.getChildren().addAll(lineLeft, orBadge, lineRight);
        return dividerRow;
    }

    private VBox buildConditionCard(int index, ConditionGroupDraft draft) {
        VBox card = new VBox(8.0);
        card.getStyleClass().add("condition-group-box");
        card.setPrefWidth(270.0);

        HBox headerRow = new HBox(8.0);
        headerRow.setAlignment(Pos.CENTER_LEFT);

        Label groupTitle = new Label("條件組 " + (index + 1) + " (Condition " + (index + 1) + ")");
        groupTitle.getStyleClass().add("section-label");

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Button clearGroupButton = new Button("清空");
        clearGroupButton.getStyleClass().add("button-pill-small");
        clearGroupButton.setMinWidth(Region.USE_PREF_SIZE);
        clearGroupButton.setOnAction(event -> {
            draft.selectedTagIds.clear();
            renderConditionGroups();
        });

        Button removeGroupButton = new Button("×");
        removeGroupButton.getStyleClass().add("button-pill-small");
        removeGroupButton.setMinWidth(Region.USE_PREF_SIZE);
        removeGroupButton.setDisable(conditionGroups.size() <= 1);
        removeGroupButton.setOnAction(event -> {
            if (conditionGroups.size() > 1) {
                conditionGroups.remove(draft);
                renderConditionGroups();
            }
        });

        headerRow.getChildren().addAll(groupTitle, spacer, clearGroupButton, removeGroupButton);

        FlowPane activeExpressionPane = new FlowPane(6.0, 6.0);
        activeExpressionPane.setAlignment(Pos.CENTER_LEFT);
        rebuildActiveExpressionPane(activeExpressionPane, draft);

        FlowPane tagsFlowPane = new FlowPane(6.0, 6.0);
        for (TagInfo tag : availableTags) {
            ToggleButton chipButton = new ToggleButton("#" + tag.getTagName());
            boolean selected = draft.selectedTagIds.contains(tag.getTagId());
            chipButton.setSelected(selected);
            applyChipStyle(chipButton, selected);

            chipButton.setOnAction(event -> {
                boolean nowSelected = chipButton.isSelected();
                if (nowSelected) {
                    draft.selectedTagIds.add(tag.getTagId());
                } else {
                    draft.selectedTagIds.remove(tag.getTagId());
                }
                applyChipStyle(chipButton, nowSelected);
                rebuildActiveExpressionPane(activeExpressionPane, draft);
                updateQueryPreview();
            });
            tagsFlowPane.getChildren().add(chipButton);
        }

        card.getChildren().addAll(headerRow, activeExpressionPane, tagsFlowPane);
        return card;
    }

    private void rebuildActiveExpressionPane(FlowPane pane, ConditionGroupDraft draft) {
        pane.getChildren().clear();
        List<String> selectedNames = resolveSelectedTagNames(draft);
        if (selectedNames.isEmpty()) {
            Label hint = new Label("點選下方標籤加入此組（組內 AND）");
            hint.getStyleClass().add("caption-label");
            pane.getChildren().add(hint);
            return;
        }
        for (int i = 0; i < selectedNames.size(); i++) {
            if (i > 0) {
                Label andLabel = new Label("AND");
                andLabel.getStyleClass().add("and-operator-label");
                pane.getChildren().add(andLabel);
            }
            Label pill = new Label("#" + selectedNames.get(i));
            pill.getStyleClass().add("tag-chip");
            pane.getChildren().add(pill);
        }
    }

    private void renderMatchedPreview(List<ImageInfo> matchedImages, boolean executed) {
        long generation = previewRenderGeneration.incrementAndGet();
        if (matchedPreviewFlowPane == null) {
            return;
        }
        matchedPreviewFlowPane.getChildren().clear();

        if (!executed) {
            Label hint = new Label("按下上方「執行篩選 / Filter」後，將於此處與主畫面同步預覽符合條件之圖片。");
            hint.getStyleClass().add("label-muted");
            matchedPreviewFlowPane.getChildren().add(hint);
            return;
        }

        if (matchedImages == null || matchedImages.isEmpty()) {
            Label empty = new Label("沒有符合目前標籤條件的已算完（done）圖片。");
            empty.getStyleClass().add("label-muted");
            matchedPreviewFlowPane.getChildren().add(empty);
            return;
        }

        List<String> highlightTags = collectDistinctSelectedTagNames();
        int previewLimit = Math.min(matchedImages.size(), 24);
        for (int i = 0; i < previewLimit; i++) {
            ImageInfo info = matchedImages.get(i);
            matchedPreviewFlowPane.getChildren().add(buildPreviewCard(info, highlightTags, generation));
        }
    }

    private VBox buildPreviewCard(ImageInfo info, List<String> highlightTags, long generation) {
        VBox card = new VBox(6.0);
        card.getStyleClass().add("search-result-card");
        card.setPrefWidth(154.0);
        card.setMinWidth(154.0);
        card.setMaxWidth(154.0);

        StackPane thumbBox = new StackPane();
        thumbBox.getStyleClass().add("search-result-thumb");
        thumbBox.setPrefHeight(92.0);
        thumbBox.setMinHeight(92.0);
        thumbBox.setMaxHeight(92.0);

        Region placeholderIcon = new Region();
        placeholderIcon.getStyleClass().add("icon-image-placeholder-small");
        thumbBox.getChildren().add(placeholderIcon);

        FxPreviewImageLoader.loadAsync(info.getFilePath(), 240, 150, decodedImage -> {
            if (previewRenderGeneration.get() != generation || decodedImage == null) {
                return;
            }
            ImageView imageView = new ImageView(decodedImage);
            imageView.setPreserveRatio(true);
            imageView.setSmooth(true);
            imageView.setFitWidth(142.0);
            imageView.setFitHeight(86.0);
            thumbBox.getChildren().setAll(imageView);
        });

        FlowPane miniTagsRow = new FlowPane(4.0, 4.0);
        if (highlightTags.isEmpty()) {
            Label filePill = new Label(extractFileName(info.getFilePath()));
            filePill.getStyleClass().add("tag-chip-mini");
            filePill.setMaxWidth(134.0);
            miniTagsRow.getChildren().add(filePill);
        } else {
            int maxChips = Math.min(3, highlightTags.size());
            for (int i = 0; i < maxChips; i++) {
                Label tagPill = new Label("#" + highlightTags.get(i));
                tagPill.getStyleClass().add("tag-chip-mini");
                miniTagsRow.getChildren().add(tagPill);
            }
        }

        card.getChildren().addAll(thumbBox, miniTagsRow);
        return card;
    }

    private List<String> collectDistinctSelectedTagNames() {
        Set<String> distinct = new LinkedHashSet<>();
        for (ConditionGroupDraft draft : conditionGroups) {
            distinct.addAll(resolveSelectedTagNames(draft));
        }
        return new ArrayList<>(distinct);
    }

    private void applyChipStyle(ToggleButton chipButton, boolean selected) {
        chipButton.getStyleClass().removeAll("tag-chip", "tag-chip-active");
        chipButton.getStyleClass().add("tag-chip");
        if (selected) {
            chipButton.getStyleClass().add("tag-chip-active");
        }
    }

    private void updateQueryPreview() {
        String displaySummary = buildDisplayQuoteSummary();
        if (displaySummary.isEmpty()) {
            queryPreviewLabel.setText("目前條件：未指定（將顯示全部已算完圖片）");
        } else {
            queryPreviewLabel.setText(displaySummary);
        }
    }

    private String buildDisplayQuoteSummary() {
        List<String> quotedGroups = new ArrayList<>();
        for (ConditionGroupDraft draft : conditionGroups) {
            List<String> names = resolveSelectedTagNames(draft);
            if (!names.isEmpty()) {
                quotedGroups.add("\"" + String.join(" + ", names) + "\"");
            }
        }
        return String.join(" OR ", quotedGroups);
    }

    private String buildQuerySummary() {
        List<String> groupExpressions = new ArrayList<>();
        for (ConditionGroupDraft draft : conditionGroups) {
            List<String> names = resolveSelectedTagNames(draft);
            if (!names.isEmpty()) {
                String joined = String.join(" AND ", names);
                groupExpressions.add(names.size() > 1 ? "(" + joined + ")" : joined);
            }
        }
        return String.join(" OR ", groupExpressions);
    }

    private List<String> resolveSelectedTagNames(ConditionGroupDraft draft) {
        List<String> names = new ArrayList<>();
        for (TagInfo tag : availableTags) {
            if (draft.selectedTagIds.contains(tag.getTagId())) {
                names.add(tag.getTagName());
            }
        }
        return names;
    }

    private String extractFileName(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return "image";
        }
        int lastSlash = Math.max(filePath.lastIndexOf('\\'), filePath.lastIndexOf('/'));
        return lastSlash >= 0 ? filePath.substring(lastSlash + 1) : filePath;
    }

    private static final class ConditionGroupDraft {
        private final Set<Integer> selectedTagIds = new LinkedHashSet<>();
    }
}
