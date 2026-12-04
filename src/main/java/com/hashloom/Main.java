package com.hashloom;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.SearchQuery;
import com.hashloom.model.SystemStatus;
import com.hashloom.service.AITaskScheduler;
import com.hashloom.service.DisplayHelper;
import com.hashloom.service.ImageImport;
import com.hashloom.service.Modifier4IMG;
import com.hashloom.service.Search;
import com.hashloom.service.Setting;
import com.hashloom.service.Sort;
import com.hashloom.service.StartupService;
import com.hashloom.service.TagUpdate;
import com.hashloom.state.AIStatusState;
import com.hashloom.ui.controller.AddTagController;
import com.hashloom.ui.controller.CPUController;
import com.hashloom.ui.controller.ChosenNoneController;
import com.hashloom.ui.controller.EmptyController;
import com.hashloom.ui.controller.GuidanceController;
import com.hashloom.ui.controller.Modifier4IMGController;
import com.hashloom.ui.controller.SearchController;
import com.hashloom.ui.controller.SettingController;
import com.hashloom.ui.controller.SortedController;
import com.hashloom.util.RuntimePaths;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.value.ChangeListener;
import javafx.fxml.FXMLLoader;
import javafx.geometry.Pos;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.Image;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.util.Callback;

import java.io.IOException;
import java.net.URL;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Hashloom 應用程式正式啟動入口（階段 4-3 全系統真實接線版，嚴格遵循 architecture.md v2）。
 *
 * <p>負責全系統真實 Service 注入、啟動閉環協調與視窗組裝（嚴格遵守分層約束，不直接依賴 Repository 或 SQL）：
 * <ol>
 *   <li>透過 {@link ServiceContainer#initializeDatabase()} 初始化 SQLite（WAL + 外鍵 + busy_timeout + 四張資料表 DDL）。</li>
 *   <li>呼叫 {@link TagUpdate#initDefaultTags()}（若 {@code TagDef} 為空則寫入系統內建預設標籤）。</li>
 *   <li>透過 {@link Setting#isFirstTime()} 檢查首次啟動狀態：
 *     <ul>
 *       <li>{@code true}（首次啟動）：載入 {@code Guidance.fxml}；使用者關閉後由 {@link GuidanceController}
 *           呼叫 {@link Setting#markFirstTimeCompleted()} 將 {@code isFirstTime} 更新為 {@code 0}，再進入資料庫空值檢查。</li>
 *       <li>{@code false}（非首次啟動）：先非同步觸發 {@link StartupService#runStartupScanAsync()} [入口 A]，
 *           前台不阻塞並立即進入資料庫空值檢查。</li>
 *     </ul>
 *   </li>
 *   <li>透過 {@link Sort#isLibraryEmpty()} 決定待機主視圖：{@code true} 載入 {@code Empty.fxml}，
 *       {@code false} 載入 {@code Sorted.fxml}。</li>
 * </ol>
 */
public class Main extends Application {

    public static final String GUIDANCE_FXML = "/com/hashloom/fxml/Guidance.fxml";
    public static final String EMPTY_FXML = "/com/hashloom/fxml/Empty.fxml";
    public static final String SETTING_FXML = "/com/hashloom/fxml/Setting.fxml";
    public static final String SORTED_FXML = "/com/hashloom/fxml/Sorted.fxml";

    private static final String APP_TITLE = "Hashloom";
    private static final String CSS_RESOURCE = "/com/hashloom/css/app.css";
    private static final String ADD_TAG_FXML = "/com/hashloom/fxml/AddTag.fxml";
    private static final String CHOSEN_NONE_FXML = "/com/hashloom/fxml/ChosenNone.fxml";
    private static final String CPU_WARNING_FXML = "/com/hashloom/fxml/CPU.fxml";
    private static final String SEARCH_FXML = "/com/hashloom/fxml/Search.fxml";
    private static final String MODIFIER_4_IMG_FXML = "/com/hashloom/fxml/Modifier4IMG.fxml";
    private static final System.Logger LOGGER = System.getLogger(Main.class.getName());

    public static final double ADDTAG_ASPECT_RATIO = 4.0 / 3.0;
    public static final double ADDTAG_MIN_WIDTH = 640.0;
    public static final double ADDTAG_MAX_WIDTH = 920.0;
    public static final double ADDTAG_OVERLAY_MARGIN = 24.0;

    private Stage primaryStage;
    private StackPane mainRootStack;
    private StackPane baseViewContainer;
    private StackPane addTagOverlayBackdrop;
    private ScrollPane addTagOverlayScrollPane;
    private Region addTagModalCard;
    private AddTagController activeAddTagController;
    private Runnable detachAddTagOverlayListeners;
    private Image applicationIcon;
    private ServiceContainer serviceContainer;
    private AIStatusState aiStatusState;
    private Setting settingService;
    private Sort sortService;
    private DisplayHelper displayHelper;
    private ImageImport imageImportService;
    private TagUpdate tagUpdateService;
    private AITaskScheduler aiTaskScheduler;
    private StartupService startupService;
    private Search searchService;
    private Modifier4IMG modifier4IMGService;

    private String activeMainViewFxml;
    private GuidanceController activeGuidanceController;
    private EmptyController activeEmptyController;
    private SortedController activeSortedController;
    private Stage searchStage;
    private SearchController activeSearchController;
    private SearchQuery lastAppliedSearchQuery;
    private boolean showingEmptyView;
    private boolean cpuWarningDialogOpen;

    private final ChangeListener<SystemStatus> mainStatusCoordinatorListener = (obs, oldStatus, newStatus) -> {
        if (showingEmptyView && sortService != null && !sortService.isLibraryEmpty()) {
            showSortedView();
            return;
        }
        if (oldStatus == SystemStatus.LOADING && newStatus == SystemStatus.STAY && activeSortedController != null) {
            if (!activeSortedController.isSearchFilterActive()) {
                lastAppliedSearchQuery = null;
            } else if (lastAppliedSearchQuery != null && searchService != null) {
                List<ImageInfo> freshMatches = searchService.searchDoneImages(lastAppliedSearchQuery);
                activeSortedController.syncFilteredImagesBeforeRefresh(freshMatches);
                if (activeSearchController != null && searchStage != null && searchStage.isShowing()) {
                    activeSearchController.refreshMatchedPreview(freshMatches);
                }
            }
        }
    };

    public static void main(String[] args) {
        launch(args);
    }

    @Override
    public void start(Stage primaryStage) {
        startWithServices(primaryStage, buildServiceContainer(), true);
    }

    /**
     * 使用指定真實 {@link ServiceContainer} 執行完整啟動協調與主視圖分流。
     *
     * @param primaryStage 主視窗 Stage
     * @param services     全系統真實服務容器
     * @param showStage    是否立即顯示實體系統視窗（自動化測試可傳入 {@code false} 避免閃爍彈窗）
     */
    public void startWithServices(Stage primaryStage, ServiceContainer services, boolean showStage) {
        this.primaryStage = Objects.requireNonNull(primaryStage, "primaryStage must not be null");
        this.serviceContainer = Objects.requireNonNull(services, "services must not be null");
        bindServices(services);

        this.primaryStage.setTitle(APP_TITLE);
        applyApplicationIcon(this.primaryStage);
        this.primaryStage.setOnCloseRequest(event -> {
            if (activeAddTagController != null && activeAddTagController.isImportingInProgress()) {
                event.consume();
            }
        });

        // 1. 對齊 architecture.md 3.1.1：SQLiteConnection 初始化 WAL / 外鍵 / 四張資料表 DDL
        this.serviceContainer.initializeDatabase();

        // 2. 對齊 architecture.md 3.1.1：首次建庫寫入內建預設標籤（TagDef 為空時寫入，TextVector = NULL）
        this.tagUpdateService.initDefaultTags();

        this.aiStatusState.statusProperty().addListener(mainStatusCoordinatorListener);

        // 3. 對齊 architecture.md 3.1.2：透過 Setting.isFirstTime() 檢查首次啟動狀態
        if (settingService.isFirstTime()) {
            showGuidanceView();
            this.primaryStage.setMaximized(true);
            if (showStage) {
                this.primaryStage.show();
            }
        } else {
            // 4. 非首次啟動：先非同步觸發 StartupService [入口 A]，前台不阻塞同步進入 Sort.isLibraryEmpty() 檢查
            startupService.runStartupScanAsync();
            openMainStandbyView();
            this.primaryStage.setMaximized(true);
            if (showStage) {
                this.primaryStage.show();
            }
        }
    }

    @Override
    public void stop() {
        if (aiStatusState != null) {
            aiStatusState.statusProperty().removeListener(mainStatusCoordinatorListener);
        }
        disposeActiveViews();
        if (serviceContainer != null) {
            serviceContainer.shutdown();
        } else if (displayHelper != null) {
            displayHelper.shutdown();
        }
    }

    public ServiceContainer getServiceContainer() {
        return serviceContainer;
    }

    public String getActiveMainViewFxml() {
        return activeMainViewFxml;
    }

    public GuidanceController getActiveGuidanceController() {
        return activeGuidanceController;
    }

    public EmptyController getActiveEmptyController() {
        return activeEmptyController;
    }

    public SortedController getActiveSortedController() {
        return activeSortedController;
    }

    public AddTagController getActiveAddTagController() {
        return activeAddTagController;
    }

    public ScrollPane getAddTagOverlayScrollPane() {
        return addTagOverlayScrollPane;
    }

    public Region getAddTagModalCard() {
        return addTagModalCard;
    }

    /**
     * 載入 {@code Setting.fxml} 並透過 ControllerFactory 將真實 {@link Setting} 服務注入 {@link SettingController}。
     */
    public FXMLLoader loadInitializedSettingView(Runnable onClose) {
        FXMLLoader loader = createLoader(SETTING_FXML, type -> {
            if (type == SettingController.class) {
                return new SettingController(settingService, onClose);
            }
            return instantiateController(type);
        });
        loadRoot(loader, SETTING_FXML);
        return loader;
    }

    private void bindServices(ServiceContainer container) {
        this.aiStatusState = container.getAiStatusState();
        this.settingService = container.getSettingService();
        this.sortService = container.getSortService();
        this.displayHelper = container.getDisplayHelper();
        this.imageImportService = container.getImageImportService();
        this.tagUpdateService = container.getTagUpdateService();
        this.aiTaskScheduler = container.getAiTaskScheduler();
        this.startupService = container.getStartupService();
        this.searchService = container.getSearchService();
        this.modifier4IMGService = container.getModifier4IMGService();
    }

    private ServiceContainer buildServiceContainer() {
        return ServiceContainer.createDefault();
    }

    private void showGuidanceView() {
        disposeActiveViews();
        showingEmptyView = false;
        FXMLLoader loader = createLoader(GUIDANCE_FXML, type -> {
            if (type == GuidanceController.class) {
                return new GuidanceController(settingService, this::openMainStandbyView);
            }
            return instantiateController(type);
        });
        Parent root = loadRoot(loader, GUIDANCE_FXML);
        GuidanceController controller = loader.getController();

        this.activeGuidanceController = controller;
        this.activeMainViewFxml = GUIDANCE_FXML;
        setPrimaryScene(root, 760.0, 520.0);
        primaryStage.setTitle(APP_TITLE + " - 新手引導");
    }

    /**
     * 對齊 architecture.md 1.4 #3 與 3.2.1：透過 Sort.isLibraryEmpty() 查詢圖庫是否為空。
     */
    private void openMainStandbyView() {
        if (sortService.isLibraryEmpty()) {
            showEmptyView();
        } else {
            showSortedView();
        }
    }

    private void showEmptyView() {
        disposeActiveViews();
        showingEmptyView = true;
        FXMLLoader loader = createLoader(EMPTY_FXML, type -> {
            if (type == EmptyController.class) {
                return new EmptyController(this::handleChooseFolderHook, this::openSettingWindow);
            }
            return instantiateController(type);
        });
        Parent root = loadRoot(loader, EMPTY_FXML);
        EmptyController controller = loader.getController();

        this.activeEmptyController = controller;
        this.activeMainViewFxml = EMPTY_FXML;
        setPrimaryScene(root, 1040.0, 680.0);
        primaryStage.setTitle(APP_TITLE);
    }

    private void showSortedView() {
        disposeActiveViews();
        showingEmptyView = false;
        FXMLLoader loader = createLoader(SORTED_FXML, type -> {
            if (type == SortedController.class) {
                return new SortedController(
                        sortService,
                        displayHelper,
                        aiStatusState,
                        this::handleChooseFolderHook,
                        this::handleOpenManageTagsHook,
                        this::handleOpenSearchHook,
                        this::openSettingWindow,
                        this::handleOpenImageModifierHook,
                        this::handleShowCpuWarningHook);
            }
            return instantiateController(type);
        });
        Parent root = loadRoot(loader, SORTED_FXML);
        SortedController controller = loader.getController();
        setPrimaryScene(root, 1180.0, 760.0);
        primaryStage.setTitle(APP_TITLE);

        this.activeSortedController = controller;
        this.activeMainViewFxml = SORTED_FXML;
    }

    private void openSettingWindow() {
        Stage settingStage = new Stage();
        settingStage.setTitle(APP_TITLE + " - Setting");
        applyApplicationIcon(settingStage);
        settingStage.initOwner(primaryStage);
        settingStage.initModality(Modality.WINDOW_MODAL);

        FXMLLoader loader = loadInitializedSettingView(settingStage::close);
        Parent root = loader.getRoot();

        Scene scene = new Scene(root, 640.0, 480.0);
        applyGlobalStylesheet(scene);
        settingStage.setScene(scene);
        settingStage.showAndWait();
    }

    /**
     * 開啟匯入精靈第一階段（AddTag.fxml part1）。
     */
    private void handleChooseFolderHook() {
        openAddTagWizard(false);
    }

    /**
     * 對齊 architecture.md 3.2.2 [v2 補齊]：獨立新增全域標籤入口，直接開啟 AddTag.fxml(part2)。
     */
    private void handleOpenManageTagsHook() {
        openAddTagWizard(true);
    }

    /**
     * 於主畫面正中央開啟匯入精靈／全域標籤覆疊卡片（AddTag.fxml）。
     * 固定長寬比例（4:3）、不可手動拉伸或拖動，僅隨主視窗尺寸自動縮放；
     * 當主視窗過小時，外層覆疊容器（類似網頁版 Google Drive 分享權限介面）自動於側邊顯示滾輪。
     */
    public void openAddTagWizard(boolean openDirectlyInPart2) {
        if (mainRootStack == null) {
            return;
        }
        if (addTagOverlayBackdrop != null) {
            if (addTagModalCard != null) {
                addTagModalCard.requestFocus();
            }
            return;
        }

        FXMLLoader loader = createLoader(ADD_TAG_FXML, type -> {
            if (type == AddTagController.class) {
                return new AddTagController(
                        imageImportService,
                        tagUpdateService,
                        aiTaskScheduler,
                        folderPath -> openChosenNoneDialog(primaryStage, folderPath),
                        this::closeAddTagOverlay,
                        this::handleAddTagCanceled,
                        this::handleAddTagCompleted,
                        openDirectlyInPart2);
            }
            return instantiateController(type);
        });
        Parent root = loadRoot(loader, ADD_TAG_FXML);
        if (!(root instanceof Region cardRegion)) {
            throw new IllegalStateException("AddTag.fxml root must be a javafx.scene.layout.Region");
        }
        AddTagController controller = loader.getController();

        StackPane overlayCenterPane = new StackPane(cardRegion);
        overlayCenterPane.setAlignment(Pos.CENTER);

        ScrollPane overlayScrollPane = new ScrollPane(overlayCenterPane);
        overlayScrollPane.getStyleClass().add("modal-overlay-scroll");
        overlayScrollPane.setFitToWidth(true);
        overlayScrollPane.setFitToHeight(true);
        overlayScrollPane.setHbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        overlayScrollPane.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        overlayScrollPane.setPannable(false);

        StackPane backdrop = new StackPane(overlayScrollPane);
        backdrop.getStyleClass().add("modal-overlay-backdrop");
        backdrop.setPickOnBounds(true);

        backdrop.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ESCAPE) {
                event.consume();
                if (!controller.isImportingInProgress()) {
                    controller.handleWindowCloseRequest();
                }
            }
        });

        Runnable syncOverlayLayout = () -> updateAddTagOverlayGeometry(cardRegion, overlayCenterPane);
        ChangeListener<Number> sizeListener = (obs, oldVal, newVal) -> syncOverlayLayout.run();

        mainRootStack.widthProperty().addListener(sizeListener);
        mainRootStack.heightProperty().addListener(sizeListener);

        this.activeAddTagController = controller;
        this.addTagModalCard = cardRegion;
        this.addTagOverlayScrollPane = overlayScrollPane;
        this.addTagOverlayBackdrop = backdrop;
        this.detachAddTagOverlayListeners = () -> {
            mainRootStack.widthProperty().removeListener(sizeListener);
            mainRootStack.heightProperty().removeListener(sizeListener);
        };

        if (baseViewContainer != null) {
            baseViewContainer.setDisable(true);
        }
        mainRootStack.getChildren().add(backdrop);
        mainRootStack.applyCss();
        mainRootStack.layout();
        syncOverlayLayout.run();
        mainRootStack.layout();
        Platform.runLater(() -> {
            syncOverlayLayout.run();
            cardRegion.requestFocus();
        });
    }

    private void updateAddTagOverlayGeometry(
            Region cardRegion,
            StackPane overlayCenterPane) {
        if (mainRootStack == null) {
            return;
        }
        double mainW = mainRootStack.getWidth();
        double mainH = mainRootStack.getHeight();
        if ((mainW <= 0 || mainH <= 0) && primaryStage != null && primaryStage.getScene() != null) {
            if (mainW <= 0) {
                mainW = primaryStage.getScene().getWidth();
            }
            if (mainH <= 0) {
                mainH = primaryStage.getScene().getHeight();
            }
        }
        if (mainW <= 0) {
            mainW = 1180.0;
        }
        if (mainH <= 0) {
            mainH = 760.0;
        }

        double desiredW = Math.min(mainW * 0.52, (mainH * 0.70) * ADDTAG_ASPECT_RATIO);
        double maxFitWithoutScrollW = Math.min(
                mainW - ADDTAG_OVERLAY_MARGIN * 2.0,
                (mainH - ADDTAG_OVERLAY_MARGIN * 2.0) * ADDTAG_ASPECT_RATIO);
        if (maxFitWithoutScrollW >= ADDTAG_MIN_WIDTH) {
            desiredW = Math.min(desiredW, maxFitWithoutScrollW);
        }

        long ratioUnit = Math.max(160L, Math.min(230L, Math.round(desiredW / 4.0)));
        double cardW = ratioUnit * 4.0;
        double cardH = ratioUnit * 3.0;

        if (cardRegion.getMinWidth() != cardW
                || cardRegion.getMinHeight() != cardH
                || cardRegion.getPrefWidth() != cardW
                || cardRegion.getPrefHeight() != cardH
                || cardRegion.getMaxWidth() != cardW
                || cardRegion.getMaxHeight() != cardH) {
            cardRegion.setMinSize(cardW, cardH);
            cardRegion.setPrefSize(cardW, cardH);
            cardRegion.setMaxSize(cardW, cardH);
        }

        double requiredW = cardW + ADDTAG_OVERLAY_MARGIN * 2.0;
        double requiredH = cardH + ADDTAG_OVERLAY_MARGIN * 2.0;
        if (overlayCenterPane.getMinWidth() != requiredW
                || overlayCenterPane.getMinHeight() != requiredH
                || overlayCenterPane.getPrefWidth() != requiredW
                || overlayCenterPane.getPrefHeight() != requiredH
                || overlayCenterPane.getMaxWidth() != Double.MAX_VALUE
                || overlayCenterPane.getMaxHeight() != Double.MAX_VALUE) {
            overlayCenterPane.setMinSize(requiredW, requiredH);
            overlayCenterPane.setPrefSize(requiredW, requiredH);
            overlayCenterPane.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
        }
    }

    private void closeAddTagOverlay() {
        if (detachAddTagOverlayListeners != null) {
            detachAddTagOverlayListeners.run();
            detachAddTagOverlayListeners = null;
        }
        if (addTagOverlayBackdrop != null && mainRootStack != null) {
            mainRootStack.getChildren().remove(addTagOverlayBackdrop);
        }
        if (baseViewContainer != null) {
            baseViewContainer.setDisable(false);
        }
        addTagOverlayBackdrop = null;
        addTagOverlayScrollPane = null;
        addTagModalCard = null;
        activeAddTagController = null;
    }

    private void openChosenNoneDialog(Stage ownerStage, String folderPath) {
        Stage warningStage = new Stage();
        warningStage.setTitle(APP_TITLE + " - 資料夾無支援圖片");
        applyApplicationIcon(warningStage);
        warningStage.initOwner(ownerStage);
        warningStage.initModality(Modality.WINDOW_MODAL);
        warningStage.setResizable(false);

        FXMLLoader loader = createLoader(CHOSEN_NONE_FXML, type -> {
            if (type == ChosenNoneController.class) {
                return new ChosenNoneController(folderPath, warningStage::close);
            }
            return instantiateController(type);
        });
        Parent root = loadRoot(loader, CHOSEN_NONE_FXML);

        Scene scene = new Scene(root, 460.0, 240.0);
        applyGlobalStylesheet(scene);
        warningStage.setScene(scene);
        warningStage.showAndWait();
    }

    private void handleAddTagCanceled() {
        if (sortService.isLibraryEmpty()) {
            if (activeSortedController != null) {
                showEmptyView();
            }
        } else if (activeSortedController == null) {
            showSortedView();
        }
    }

    private void handleAddTagCompleted() {
        if (sortService.isLibraryEmpty()) {
            showEmptyView();
        } else if (activeSortedController != null) {
            if (aiStatusState.getStatus() != SystemStatus.LOADING) {
                activeSortedController.refreshGrid();
            }
            if (activeSearchController != null && searchStage != null && searchStage.isShowing()) {
                activeSearchController.refreshAvailableTags();
            }
        } else {
            showSortedView();
        }
    }

    /**
     * 開啟標籤條件篩選視窗（Search.fxml）。
     * 採非阻塞子視窗（Modality.NONE），支援於背景算圖（loading）期間即時篩選並預覽已算完圖片。
     */
    private void handleOpenSearchHook() {
        if (searchStage != null && searchStage.isShowing()) {
            if (activeSearchController != null) {
                activeSearchController.refreshAvailableTags();
            }
            searchStage.toFront();
            searchStage.requestFocus();
            return;
        }

        Stage stage = new Stage();
        stage.setTitle(APP_TITLE + " - Search");
        applyApplicationIcon(stage);
        stage.initOwner(primaryStage);
        stage.initModality(Modality.NONE);

        FXMLLoader loader = createLoader(SEARCH_FXML, type -> {
            if (type == SearchController.class) {
                return new SearchController(
                        searchService,
                        this::handleSearchResultsReceived,
                        this::handleSearchFilterCleared,
                        stage::close);
            }
            return instantiateController(type);
        });
        Parent root = loadRoot(loader, SEARCH_FXML);
        SearchController controller = loader.getController();

        stage.setOnHidden(event -> {
            if (searchStage == stage) {
                searchStage = null;
                activeSearchController = null;
            }
        });

        Scene scene = new Scene(root, 760.0, 560.0);
        applyGlobalStylesheet(scene);
        stage.setScene(scene);

        this.searchStage = stage;
        this.activeSearchController = controller;
        stage.show();
    }

    private void handleSearchResultsReceived(List<ImageInfo> matchedImages, String querySummary) {
        if (activeSearchController != null) {
            this.lastAppliedSearchQuery = activeSearchController.getLastExecutedQuery();
        }
        if (activeSortedController != null) {
            activeSortedController.applySearchResults(matchedImages, querySummary);
        }
    }

    private void handleSearchFilterCleared() {
        this.lastAppliedSearchQuery = null;
        if (activeSortedController != null) {
            activeSortedController.clearSearchFilter();
        }
    }

    private void closeSearchWindow() {
        if (searchStage != null) {
            searchStage.close();
            searchStage = null;
            activeSearchController = null;
        }
    }

    /**
     * 雙擊圖片開啟單圖檢視與手動標籤編輯視窗（Modifier4IMG.fxml）。
     */
    private void handleOpenImageModifierHook(ImageInfo imageInfo) {
        if (imageInfo == null) {
            return;
        }

        Stage modifierStage = new Stage();
        modifierStage.setTitle(APP_TITLE + " - Modifier4IMG");
        applyApplicationIcon(modifierStage);
        modifierStage.initOwner(primaryStage);
        modifierStage.initModality(Modality.WINDOW_MODAL);

        FXMLLoader loader = createLoader(MODIFIER_4_IMG_FXML, type -> {
            if (type == Modifier4IMGController.class) {
                return new Modifier4IMGController(
                        modifier4IMGService,
                        imageInfo.getImageHash(),
                        this::handleImageTagsSaved,
                        modifierStage::close);
            }
            return instantiateController(type);
        });
        Parent root = loadRoot(loader, MODIFIER_4_IMG_FXML);

        Scene scene = new Scene(root, 920.0, 600.0);
        applyGlobalStylesheet(scene);
        modifierStage.setScene(scene);
        modifierStage.showAndWait();
    }

    private void handleImageTagsSaved() {
        if (activeSortedController == null || aiStatusState.getStatus() == SystemStatus.LOADING) {
            return;
        }
        if (!activeSortedController.isSearchFilterActive()) {
            activeSortedController.refreshGrid();
        }
    }

    /**
     * 開啟 CPU 降級警告對話框（CPU.fxml / WarningCPU.fxml）。
     */
    private void handleShowCpuWarningHook() {
        Platform.runLater(this::openCpuWarningDialog);
    }

    private void openCpuWarningDialog() {
        if (cpuWarningDialogOpen || primaryStage == null) {
            return;
        }
        if (!primaryStage.isShowing()) {
            ChangeListener<Boolean> deferredShow = new ChangeListener<>() {
                @Override
                public void changed(
                        javafx.beans.value.ObservableValue<? extends Boolean> obs,
                        Boolean wasShowing,
                        Boolean isNowShowing) {
                    if (Boolean.TRUE.equals(isNowShowing)) {
                        primaryStage.showingProperty().removeListener(this);
                        Platform.runLater(Main.this::openCpuWarningDialog);
                    }
                }
            };
            primaryStage.showingProperty().addListener(deferredShow);
            return;
        }
        cpuWarningDialogOpen = true;

        Stage cpuStage = new Stage();
        cpuStage.setTitle(APP_TITLE + " - CPU 降級警告");
        applyApplicationIcon(cpuStage);
        cpuStage.initOwner(primaryStage);
        cpuStage.initModality(Modality.WINDOW_MODAL);
        cpuStage.setResizable(false);
        cpuStage.setOnHidden(event -> cpuWarningDialogOpen = false);

        FXMLLoader loader = createLoader(CPU_WARNING_FXML, type -> {
            if (type == CPUController.class) {
                return new CPUController(cpuStage::close);
            }
            return instantiateController(type);
        });
        Parent root = loadRoot(loader, CPU_WARNING_FXML);

        Scene scene = new Scene(root, 480.0, 250.0);
        applyGlobalStylesheet(scene);
        cpuStage.setScene(scene);
        cpuStage.show();
    }

    private void setPrimaryScene(Parent root, double width, double height) {
        if (mainRootStack == null) {
            baseViewContainer = new StackPane(root);
            mainRootStack = new StackPane(baseViewContainer);
            Scene scene = new Scene(mainRootStack, width, height);
            applyGlobalStylesheet(scene);
            primaryStage.setMinWidth(480.0);
            primaryStage.setMinHeight(360.0);
            primaryStage.setScene(scene);
        } else {
            baseViewContainer.getChildren().setAll(root);
        }
    }

    /**
     * 依執行期路徑規則（安裝目錄外部圖示優先，回退 classpath 內建圖示）載入應用程式圖示。
     */
    static Optional<Image> loadApplicationIcon() {
        Optional<URL> iconUrl = RuntimePaths.resolveApplicationIconUrl();
        if (iconUrl.isPresent()) {
            Optional<Image> loaded = tryLoadImage(iconUrl.get());
            if (loaded.isPresent()) {
                return loaded;
            }
        }
        URL fallbackClasspathUrl = Main.class.getResource(RuntimePaths.DEFAULT_ICON_CLASSPATH_RESOURCE);
        if (fallbackClasspathUrl != null
                && (iconUrl.isEmpty() || !fallbackClasspathUrl.equals(iconUrl.get()))) {
            return tryLoadImage(fallbackClasspathUrl);
        }
        LOGGER.log(System.Logger.Level.WARNING, "Application icon resource was not found");
        return Optional.empty();
    }

    private static Optional<Image> tryLoadImage(URL url) {
        try {
            Image image = new Image(url.toExternalForm());
            if (image.isError()) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "Failed to decode application icon from: " + url, image.getException());
                return Optional.empty();
            }
            return Optional.of(image);
        } catch (RuntimeException ex) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "Unexpected error loading application icon from: " + url, ex);
            return Optional.empty();
        }
    }

    private void applyApplicationIcon(Stage stage) {
        if (stage == null) {
            return;
        }
        if (applicationIcon == null) {
            applicationIcon = loadApplicationIcon().orElse(null);
        }
        if (applicationIcon != null && !stage.getIcons().contains(applicationIcon)) {
            stage.getIcons().add(applicationIcon);
        }
    }

    private void applyGlobalStylesheet(Scene scene) {
        URL cssUrl = Objects.requireNonNull(getClass().getResource(CSS_RESOURCE), "Missing stylesheet: " + CSS_RESOURCE);
        String externalForm = cssUrl.toExternalForm();
        if (!scene.getStylesheets().contains(externalForm)) {
            scene.getStylesheets().add(externalForm);
        }
    }

    private FXMLLoader createLoader(String fxmlPath, Callback<Class<?>, Object> controllerFactory) {
        URL fxmlUrl = Objects.requireNonNull(getClass().getResource(fxmlPath), "Missing FXML resource: " + fxmlPath);
        FXMLLoader loader = new FXMLLoader(fxmlUrl);
        if (controllerFactory != null) {
            loader.setControllerFactory(controllerFactory);
        }
        return loader;
    }

    private static Object instantiateController(Class<?> type) {
        try {
            return type.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Failed to instantiate controller: " + type.getName(), ex);
        }
    }

    private Parent loadRoot(FXMLLoader loader, String fxmlPath) {
        try {
            return loader.load();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load FXML: " + fxmlPath, ex);
        }
    }

    private void disposeActiveViews() {
        closeAddTagOverlay();
        closeSearchWindow();
        lastAppliedSearchQuery = null;
        activeGuidanceController = null;
        activeEmptyController = null;
        if (activeSortedController != null) {
            activeSortedController.dispose();
            activeSortedController = null;
        }
    }
}
