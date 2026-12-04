package com.hashloom;

import com.hashloom.repository.AppDataDirectory;
import com.hashloom.repository.BasicInfoRepo;
import com.hashloom.repository.ConfigManager;
import com.hashloom.repository.EmbeddingRepo;
import com.hashloom.repository.ImageTagRepo;
import com.hashloom.repository.SQLiteConnection;
import com.hashloom.repository.TagDefRepo;
import com.hashloom.service.AITaskScheduler;
import com.hashloom.service.DisplayHelper;
import com.hashloom.service.GetEXIF;
import com.hashloom.service.GetHash;
import com.hashloom.service.GetTagBoolean;
import com.hashloom.service.HardwareDetector;
import com.hashloom.service.HashTool;
import com.hashloom.service.ImageImport;
import com.hashloom.service.Modifier4IMG;
import com.hashloom.service.Search;
import com.hashloom.service.Setting;
import com.hashloom.service.SigLIPInference;
import com.hashloom.service.Sort;
import com.hashloom.service.SortTool;
import com.hashloom.service.StartupService;
import com.hashloom.service.TagUpdate;
import com.hashloom.service.impl.AITaskSchedulerImpl;
import com.hashloom.service.impl.DisplayHelperImpl;
import com.hashloom.service.impl.ImageImportImpl;
import com.hashloom.service.impl.Modifier4IMGImpl;
import com.hashloom.service.impl.SearchImpl;
import com.hashloom.service.impl.SettingImpl;
import com.hashloom.service.impl.SortImpl;
import com.hashloom.service.impl.StartupServiceImpl;
import com.hashloom.service.impl.TagUpdateImpl;
import com.hashloom.state.AIStatusState;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Hashloom 全系統真實服務組裝入口（DI / Factory，階段 4-3 正式版）。
 *
 * <p>統一組裝 Part 2～4-2 完成之全部真實 Repository、Shared Status 與 Service 實例（零 Mock 殘留）：
 * <ul>
 *   <li>Repository 層：{@link SQLiteConnection}（WAL + 外鍵 + busy_timeout + DDL）、{@link ConfigManager}、
 *       {@link BasicInfoRepo}、{@link TagDefRepo}、{@link ImageTagRepo}、{@link EmbeddingRepo}</li>
 *   <li>Shared Status 層：{@link AIStatusState}</li>
 *   <li>Service / Helper 層：{@link SettingImpl}、{@link GetEXIF}、{@link HashTool}、{@link GetHash}、
 *       {@link ImageImportImpl}、{@link SortTool}、{@link SortImpl}、{@link DisplayHelperImpl}、
 *       {@link TagUpdateImpl}、{@link HardwareDetector}、{@link SigLIPInference}、{@link GetTagBoolean}、
 *       {@link AITaskSchedulerImpl}、{@link SearchImpl}、{@link Modifier4IMGImpl}、{@link StartupServiceImpl}</li>
 * </ul>
 */
public final class ServiceContainer {

    private final SQLiteConnection sqliteConnection;
    private final ConfigManager configManager;
    private final BasicInfoRepo basicInfoRepo;
    private final TagDefRepo tagDefRepo;
    private final ImageTagRepo imageTagRepo;
    private final EmbeddingRepo embeddingRepo;

    private final AIStatusState aiStatusState;
    private final Setting settingService;
    private final ImageImport imageImportService;
    private final Sort sortService;
    private final DisplayHelper displayHelper;
    private final StartupService startupService;
    private final TagUpdate tagUpdateService;
    private final AITaskScheduler aiTaskScheduler;
    private final Search searchService;
    private final Modifier4IMG modifier4IMGService;
    private final SigLIPInference sigLipInference;

    private ServiceContainer(
            SQLiteConnection sqliteConnection,
            ConfigManager configManager,
            BasicInfoRepo basicInfoRepo,
            TagDefRepo tagDefRepo,
            ImageTagRepo imageTagRepo,
            EmbeddingRepo embeddingRepo,
            AIStatusState aiStatusState,
            Setting settingService,
            ImageImport imageImportService,
            Sort sortService,
            DisplayHelper displayHelper,
            StartupService startupService,
            TagUpdate tagUpdateService,
            AITaskScheduler aiTaskScheduler,
            Search searchService,
            Modifier4IMG modifier4IMGService,
            SigLIPInference sigLipInference) {
        this.sqliteConnection = Objects.requireNonNull(sqliteConnection, "sqliteConnection must not be null");
        this.configManager = Objects.requireNonNull(configManager, "configManager must not be null");
        this.basicInfoRepo = Objects.requireNonNull(basicInfoRepo, "basicInfoRepo must not be null");
        this.tagDefRepo = Objects.requireNonNull(tagDefRepo, "tagDefRepo must not be null");
        this.imageTagRepo = Objects.requireNonNull(imageTagRepo, "imageTagRepo must not be null");
        this.embeddingRepo = Objects.requireNonNull(embeddingRepo, "embeddingRepo must not be null");
        this.aiStatusState = Objects.requireNonNull(aiStatusState, "aiStatusState must not be null");
        this.settingService = Objects.requireNonNull(settingService, "settingService must not be null");
        this.imageImportService = Objects.requireNonNull(imageImportService, "imageImportService must not be null");
        this.sortService = Objects.requireNonNull(sortService, "sortService must not be null");
        this.displayHelper = Objects.requireNonNull(displayHelper, "displayHelper must not be null");
        this.startupService = Objects.requireNonNull(startupService, "startupService must not be null");
        this.tagUpdateService = Objects.requireNonNull(tagUpdateService, "tagUpdateService must not be null");
        this.aiTaskScheduler = Objects.requireNonNull(aiTaskScheduler, "aiTaskScheduler must not be null");
        this.searchService = Objects.requireNonNull(searchService, "searchService must not be null");
        this.modifier4IMGService = Objects.requireNonNull(modifier4IMGService, "modifier4IMGService must not be null");
        this.sigLipInference = sigLipInference;
    }

    /**
     * 建立正式環境全系統真實服務容器（使用預設目錄 {@code %LOCALAPPDATA%\Hashloom}）。
     */
    public static ServiceContainer createDefault() {
        return createInDirectory(AppDataDirectory.resolveDefault());
    }

    /**
     * 於指定資料目錄建立全系統真實服務容器（供正式啟動與隔離整合測試共用）。
     */
    public static ServiceContainer createInDirectory(Path dataDirectory) {
        return createInDirectory(
                dataDirectory,
                new HardwareDetector(),
                new SigLIPInference(),
                new GetTagBoolean(),
                null,
                null);
    }

    /**
     * 於指定資料目錄建立全系統真實服務容器，並注入指定之硬體偵測器、ONNX 模型推論實例與相似度閾值服務
     * （供端對端整合測試以受控測試模型與硬體模式執行真實全鏈路驗證）。
     */
    public static ServiceContainer createInDirectory(
            Path dataDirectory,
            HardwareDetector hardwareDetector,
            SigLIPInference sigLipInference,
            GetTagBoolean getTagBoolean) {
        return createInDirectory(
                dataDirectory,
                Objects.requireNonNull(hardwareDetector, "hardwareDetector must not be null"),
                Objects.requireNonNull(sigLipInference, "sigLipInference must not be null"),
                Objects.requireNonNull(getTagBoolean, "getTagBoolean must not be null"),
                null,
                null);
    }

    /**
     * 於指定資料目錄建立真實服務容器，並允許覆寫 {@link AITaskScheduler} 或 {@link TagUpdate}（供啟動順序觀測測試使用）。
     */
    public static ServiceContainer createInDirectory(
            Path dataDirectory,
            AITaskScheduler customScheduler,
            TagUpdate customTagUpdate) {
        return createInDirectory(
                dataDirectory,
                new HardwareDetector(),
                new SigLIPInference(),
                new GetTagBoolean(),
                customScheduler,
                customTagUpdate);
    }

    private static ServiceContainer createInDirectory(
            Path dataDirectory,
            HardwareDetector hardwareDetector,
            SigLIPInference sigLipInference,
            GetTagBoolean getTagBoolean,
            AITaskScheduler customScheduler,
            TagUpdate customTagUpdate) {
        Objects.requireNonNull(dataDirectory, "dataDirectory must not be null");

        SQLiteConnection sqliteConnection = SQLiteConnection.inDirectory(dataDirectory);
        sqliteConnection.initialize();

        ConfigManager configManager = ConfigManager.inDirectory(dataDirectory);
        BasicInfoRepo basicInfoRepo = new BasicInfoRepo(sqliteConnection);
        TagDefRepo tagDefRepo = new TagDefRepo(sqliteConnection);
        ImageTagRepo imageTagRepo = new ImageTagRepo(sqliteConnection);
        EmbeddingRepo embeddingRepo = new EmbeddingRepo(sqliteConnection);

        AIStatusState aiStatusState = new AIStatusState();

        Setting settingService = new SettingImpl(configManager);
        ImageImport imageImportService = new ImageImportImpl(
                new GetEXIF(),
                new GetHash(new HashTool()),
                basicInfoRepo,
                configManager);
        Sort sortService = new SortImpl(basicInfoRepo, new SortTool());
        DisplayHelper displayHelper = new DisplayHelperImpl();

        TagUpdate tagUpdateService = customTagUpdate != null
                ? customTagUpdate
                : new TagUpdateImpl(sqliteConnection, tagDefRepo, basicInfoRepo);

        AITaskScheduler aiTaskScheduler = customScheduler != null
                ? customScheduler
                : new AITaskSchedulerImpl(
                        tagDefRepo,
                        basicInfoRepo,
                        imageTagRepo,
                        embeddingRepo,
                        Objects.requireNonNull(hardwareDetector, "hardwareDetector must not be null"),
                        Objects.requireNonNull(sigLipInference, "sigLipInference must not be null"),
                        Objects.requireNonNull(getTagBoolean, "getTagBoolean must not be null"),
                        aiStatusState);

        Search searchService = new SearchImpl(tagDefRepo, imageTagRepo, basicInfoRepo);
        Modifier4IMG modifier4IMGService = new Modifier4IMGImpl(basicInfoRepo, tagDefRepo, imageTagRepo);

        StartupService startupService = new StartupServiceImpl(
                basicInfoRepo,
                tagDefRepo,
                configManager,
                imageImportService,
                aiTaskScheduler,
                aiStatusState);

        return new ServiceContainer(
                sqliteConnection,
                configManager,
                basicInfoRepo,
                tagDefRepo,
                imageTagRepo,
                embeddingRepo,
                aiStatusState,
                settingService,
                imageImportService,
                sortService,
                displayHelper,
                startupService,
                tagUpdateService,
                aiTaskScheduler,
                searchService,
                modifier4IMGService,
                customScheduler == null ? sigLipInference : null);
    }

    /**
     * 確保 SQLite 資料庫連線、WAL 模式、外鍵約束與四張資料表 DDL 已完成初始化（可重入）。
     */
    public void initializeDatabase() {
        sqliteConnection.initialize();
    }

    public void shutdown() {
        displayHelper.shutdown();
        if (sigLipInference != null && !aiTaskScheduler.isRunning()) {
            sigLipInference.releaseSessions();
        }
    }

    public SQLiteConnection getSqliteConnection() {
        return sqliteConnection;
    }

    public ConfigManager getConfigManager() {
        return configManager;
    }

    public BasicInfoRepo getBasicInfoRepo() {
        return basicInfoRepo;
    }

    public TagDefRepo getTagDefRepo() {
        return tagDefRepo;
    }

    public ImageTagRepo getImageTagRepo() {
        return imageTagRepo;
    }

    public EmbeddingRepo getEmbeddingRepo() {
        return embeddingRepo;
    }

    public AIStatusState getAiStatusState() {
        return aiStatusState;
    }

    public Setting getSettingService() {
        return settingService;
    }

    public ImageImport getImageImportService() {
        return imageImportService;
    }

    public Sort getSortService() {
        return sortService;
    }

    public DisplayHelper getDisplayHelper() {
        return displayHelper;
    }

    public StartupService getStartupService() {
        return startupService;
    }

    public TagUpdate getTagUpdateService() {
        return tagUpdateService;
    }

    public AITaskScheduler getAiTaskScheduler() {
        return aiTaskScheduler;
    }

    public Search getSearchService() {
        return searchService;
    }

    public Modifier4IMG getModifier4IMGService() {
        return modifier4IMGService;
    }
}
