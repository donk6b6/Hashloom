package com.hashloom.repository;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.hashloom.model.AppSettings;
import com.hashloom.model.FolderBinding;
import com.hashloom.model.ScanScope;
import com.hashloom.util.RuntimePaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 本地設定檔 config.json 之讀寫 Repository（對齊 architecture.md 2.5）。
 *
 * <pre>
 * {
 *   "isFirstTime": 1,
 *   "boundFolders": [ { "path": "C:\\Users\\Example\\Pictures", "includeSubfolders": true } ]
 * }
 * </pre>
 *
 * <ul>
 *   <li>預設位置為 %LOCALAPPDATA%\Hashloom\config.json；測試可透過建構子注入自訂路徑。</li>
 *   <li>檔案不存在時自動建立預設值（isFirstTime = 1、boundFolders = []）。</li>
 *   <li>追加資料夾時先正規化路徑並去重；相同路徑已存在時，僅於 includeSubfolders 由 false 改為 true 時更新。</li>
 *   <li>檔案內容損毀（非合法 JSON）時，將原檔另存為 config.json.corrupt-時間戳 後重建預設值（不刪除原始內容）。</li>
 *   <li>寫入採「暫存檔 + 原子搬移」，避免寫入中斷導致設定檔半毀。</li>
 * </ul>
 * 建構子不進行任何磁碟 I/O；首次讀寫時才建立目錄與檔案。所有公開方法以實例鎖序列化。
 */
public class ConfigManager {

    public static final String CONFIG_FILE_NAME = RuntimePaths.CONFIG_FILE_NAME;

    static final String KEY_IS_FIRST_TIME = "isFirstTime";
    static final String KEY_BOUND_FOLDERS = "boundFolders";
    static final String KEY_PATH = "path";
    static final String KEY_INCLUDE_SUBFOLDERS = "includeSubfolders";

    private static final System.Logger LOGGER = System.getLogger(ConfigManager.class.getName());
    private static final DateTimeFormatter BACKUP_SUFFIX_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path configFile;

    /**
     * 使用預設位置 %LOCALAPPDATA%\Hashloom\config.json。
     */
    public ConfigManager() {
        this(RuntimePaths.resolveConfigFile());
    }

    /**
     * 注入自訂設定檔完整路徑（供測試或可攜模式使用）。
     */
    public ConfigManager(Path configFile) {
        this.configFile = Objects.requireNonNull(configFile, "configFile must not be null").toAbsolutePath().normalize();
    }

    /**
     * 於指定資料目錄下使用 config.json。
     */
    public static ConfigManager inDirectory(Path dataDirectory) {
        Objects.requireNonNull(dataDirectory, "dataDirectory must not be null");
        return new ConfigManager(dataDirectory.resolve(CONFIG_FILE_NAME));
    }

    public Path getConfigFile() {
        return configFile;
    }

    // ------------------------------------------------------------------ isFirstTime

    public synchronized boolean isFirstTime() {
        return readDocument().firstTime();
    }

    public synchronized void setFirstTime(boolean firstTime) {
        ConfigDocument current = readDocument();
        if (current.firstTime() != firstTime) {
            writeDocument(new ConfigDocument(firstTime, current.boundFolders()));
        }
    }

    // ------------------------------------------------------------------ boundFolders

    public synchronized List<FolderBinding> getBoundFolders() {
        return readDocument().boundFolders();
    }

    /**
     * 追加綁定資料夾（路徑正規化 + 去重）。
     *
     * @return 設定檔是否有變更（新增項目，或既有項目 includeSubfolders 由 false 升級為 true）
     */
    public synchronized boolean addBoundFolder(String folderPath, boolean includeSubfolders) {
        String normalizedPath = normalizeFolderPath(folderPath);
        String targetKey = pathKey(normalizedPath);
        ConfigDocument current = readDocument();
        List<FolderBinding> folders = new ArrayList<>(current.boundFolders());

        for (int index = 0; index < folders.size(); index++) {
            FolderBinding existing = folders.get(index);
            if (!pathKey(existing.getFolderPath()).equals(targetKey)) {
                continue;
            }
            if (includeSubfolders && existing.getScanScope() == ScanScope.CURRENT_FOLDER_ONLY) {
                folders.set(index, new FolderBinding(existing.getFolderPath(), ScanScope.INCLUDE_SUBFOLDERS));
                writeDocument(new ConfigDocument(current.firstTime(), folders));
                return true;
            }
            return false;
        }

        folders.add(new FolderBinding(normalizedPath, toScope(includeSubfolders)));
        writeDocument(new ConfigDocument(current.firstTime(), folders));
        return true;
    }

    public boolean addBoundFolder(FolderBinding binding) {
        Objects.requireNonNull(binding, "binding must not be null");
        return addBoundFolder(binding.getFolderPath(), binding.getScanScope() == ScanScope.INCLUDE_SUBFOLDERS);
    }

    /**
     * 以使用者於設定畫面明確編輯後之清單整批取代既有綁定（允許調整掃描範圍或移除項目）。
     * 清單內部重複路徑仍會正規化去重，重複項目間依「false -> true 可升級」規則合併。
     */
    public synchronized void replaceBoundFolders(List<FolderBinding> folders) {
        ConfigDocument current = readDocument();
        writeDocument(new ConfigDocument(current.firstTime(), normalizeAndDeduplicate(folders)));
    }

    // ------------------------------------------------------------------ snapshot

    public synchronized AppSettings loadSettings() {
        ConfigDocument document = readDocument();
        return new AppSettings(document.firstTime(), document.boundFolders());
    }

    /**
     * 以單次原子寫入同時儲存 isFirstTime 與綁定資料夾清單。
     */
    public synchronized void saveSettings(AppSettings settings) {
        Objects.requireNonNull(settings, "settings must not be null");
        writeDocument(new ConfigDocument(settings.isFirstTime(), normalizeAndDeduplicate(settings.getBoundFolders())));
    }

    // ------------------------------------------------------------------ path normalization

    /**
     * 正規化資料夾路徑：去首尾空白 -> 絕對路徑 -> 移除 . / .. 與多餘分隔符 -> 若路徑存在則取 toRealPath()
     * （展開 8.3 短檔名、統一實際大小寫）。路徑不存在（如外接磁碟未掛載）時保留字面正規化結果。
     */
    public static String normalizeFolderPath(String folderPath) {
        if (folderPath == null || folderPath.isBlank()) {
            throw new IllegalArgumentException("folderPath must not be blank");
        }
        Path path;
        try {
            path = Paths.get(folderPath.strip()).toAbsolutePath().normalize();
        } catch (InvalidPathException ex) {
            throw new IllegalArgumentException("Invalid folder path: " + folderPath, ex);
        }
        try {
            path = path.toRealPath();
        } catch (IOException | SecurityException ignored) {
            // 路徑暫時不存在：沿用字面正規化結果
        }
        return path.toString();
    }

    /**
     * 去重比對鍵：字面正規化後統一小寫（Windows 檔案系統大小寫不敏感）。不觸碰磁碟。
     */
    static String pathKey(String folderPath) {
        String lexical;
        try {
            lexical = Paths.get(folderPath.strip()).toAbsolutePath().normalize().toString();
        } catch (InvalidPathException ex) {
            lexical = folderPath.strip();
        }
        return lexical.toLowerCase(Locale.ROOT);
    }

    private static List<FolderBinding> normalizeAndDeduplicate(List<FolderBinding> folders) {
        Objects.requireNonNull(folders, "folders must not be null");
        Map<String, FolderBinding> deduplicated = new LinkedHashMap<>();
        for (FolderBinding folder : folders) {
            if (folder == null || folder.getFolderPath().isBlank()) {
                continue;
            }
            String normalizedPath = normalizeFolderPath(folder.getFolderPath());
            mergeInto(deduplicated, new FolderBinding(normalizedPath, folder.getScanScope()));
        }
        return new ArrayList<>(deduplicated.values());
    }

    private static void mergeInto(Map<String, FolderBinding> target, FolderBinding candidate) {
        String key = pathKey(candidate.getFolderPath());
        FolderBinding existing = target.get(key);
        if (existing == null) {
            target.put(key, candidate);
        } else if (existing.getScanScope() == ScanScope.CURRENT_FOLDER_ONLY
                && candidate.getScanScope() == ScanScope.INCLUDE_SUBFOLDERS) {
            target.put(key, new FolderBinding(existing.getFolderPath(), ScanScope.INCLUDE_SUBFOLDERS));
        }
    }

    private static ScanScope toScope(boolean includeSubfolders) {
        return includeSubfolders ? ScanScope.INCLUDE_SUBFOLDERS : ScanScope.CURRENT_FOLDER_ONLY;
    }

    // ------------------------------------------------------------------ file I/O

    private ConfigDocument readDocument() {
        if (!Files.exists(configFile)) {
            ConfigDocument defaults = ConfigDocument.defaults();
            writeDocument(defaults);
            return defaults;
        }
        String content;
        try {
            content = Files.readString(configFile, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new RepositoryException("Failed to read config file: " + configFile, ex);
        }
        try {
            return parse(content);
        } catch (JsonParseException | IllegalStateException ex) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "config.json is malformed; backing up and recreating defaults: " + configFile, ex);
            backupCorruptedFile();
            ConfigDocument defaults = ConfigDocument.defaults();
            writeDocument(defaults);
            return defaults;
        }
    }

    private static ConfigDocument parse(String content) {
        JsonElement root = JsonParser.parseString(content);
        if (!root.isJsonObject()) {
            throw new JsonParseException("config.json root must be a JSON object");
        }
        JsonObject object = root.getAsJsonObject();
        boolean firstTime = parseFirstTime(object.get(KEY_IS_FIRST_TIME));

        Map<String, FolderBinding> folders = new LinkedHashMap<>();
        JsonElement foldersElement = object.get(KEY_BOUND_FOLDERS);
        if (foldersElement != null && foldersElement.isJsonArray()) {
            for (JsonElement entry : foldersElement.getAsJsonArray()) {
                if (!entry.isJsonObject()) {
                    continue;
                }
                JsonObject folderObject = entry.getAsJsonObject();
                JsonElement pathElement = folderObject.get(KEY_PATH);
                if (pathElement == null || !pathElement.isJsonPrimitive()) {
                    continue;
                }
                String path = pathElement.getAsString();
                if (path.isBlank()) {
                    continue;
                }
                boolean includeSubfolders = parseBoolean(folderObject.get(KEY_INCLUDE_SUBFOLDERS));
                mergeInto(folders, new FolderBinding(path.strip(), toScope(includeSubfolders)));
            }
        }
        return new ConfigDocument(firstTime, new ArrayList<>(folders.values()));
    }

    /** isFirstTime 缺失時視為首次啟動（1）；僅明確為 0 / false 時視為非首次。 */
    private static boolean parseFirstTime(JsonElement element) {
        if (element == null || !element.isJsonPrimitive()) {
            return true;
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (primitive.isBoolean()) {
            return primitive.getAsBoolean();
        }
        if (primitive.isNumber()) {
            return primitive.getAsInt() != 0;
        }
        String text = primitive.getAsString().strip();
        return !("0".equals(text) || "false".equalsIgnoreCase(text));
    }

    private static boolean parseBoolean(JsonElement element) {
        if (element == null || !element.isJsonPrimitive()) {
            return false;
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (primitive.isBoolean()) {
            return primitive.getAsBoolean();
        }
        if (primitive.isNumber()) {
            return primitive.getAsInt() != 0;
        }
        String text = primitive.getAsString().strip();
        return "true".equalsIgnoreCase(text) || "1".equals(text);
    }

    private void writeDocument(ConfigDocument document) {
        JsonObject root = new JsonObject();
        root.addProperty(KEY_IS_FIRST_TIME, document.firstTime() ? 1 : 0);
        JsonArray folders = new JsonArray();
        for (FolderBinding binding : document.boundFolders()) {
            JsonObject folder = new JsonObject();
            folder.addProperty(KEY_PATH, binding.getFolderPath());
            folder.addProperty(KEY_INCLUDE_SUBFOLDERS, binding.getScanScope() == ScanScope.INCLUDE_SUBFOLDERS);
            folders.add(folder);
        }
        root.add(KEY_BOUND_FOLDERS, folders);

        Path directory = configFile.getParent();
        Path tempFile = configFile.resolveSibling(configFile.getFileName() + ".tmp");
        try {
            if (directory != null) {
                RuntimePaths.ensureDirectoryExists(directory);
            }
            Files.writeString(tempFile, GSON.toJson(root) + System.lineSeparator(), StandardCharsets.UTF_8);
            try {
                Files.move(tempFile, configFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tempFile, configFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            throw new RepositoryException("Failed to write config file: " + configFile, ex);
        }
    }

    private void backupCorruptedFile() {
        Path backup = configFile.resolveSibling(
                configFile.getFileName() + ".corrupt-" + LocalDateTime.now().format(BACKUP_SUFFIX_FORMAT));
        try {
            Files.move(configFile, backup, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            throw new RepositoryException("Failed to back up malformed config file: " + configFile, ex);
        }
    }

    private record ConfigDocument(boolean firstTime, List<FolderBinding> boundFolders) {
        private ConfigDocument {
            boundFolders = Collections.unmodifiableList(new ArrayList<>(boundFolders));
        }

        static ConfigDocument defaults() {
            return new ConfigDocument(true, List.of());
        }
    }
}
