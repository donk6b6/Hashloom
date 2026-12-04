package com.hashloom.repository;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.hashloom.model.AppSettings;
import com.hashloom.model.FolderBinding;
import com.hashloom.model.ScanScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 ConfigManager：預設檔案建立、JSON Schema（isFirstTime 0/1 與 boundFolders）、
 * 路徑正規化與去重、includeSubfolders 升級規則、設定快照讀寫與損毀備份恢復。
 * 所有測試皆使用 @TempDir，不觸碰本機 %LOCALAPPDATA%。
 */
class ConfigManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void defaultLocationPointsToLocalAppDataHashloomWithoutCreatingFile() {
        ConfigManager defaultManager = new ConfigManager();
        assertEquals(AppDataDirectory.resolveDefault().resolve(ConfigManager.CONFIG_FILE_NAME),
                defaultManager.getConfigFile());
        assertTrue(defaultManager.getConfigFile().getParent().endsWith("Hashloom"));
    }

    @Test
    void missingConfigFileAutoCreatesDefaults() throws IOException {
        Path configFile = tempDir.resolve("nested").resolve("config.json");
        ConfigManager manager = new ConfigManager(configFile);
        assertFalse(Files.exists(configFile), "Constructor must not touch disk");

        assertTrue(manager.isFirstTime());
        assertTrue(manager.getBoundFolders().isEmpty());
        assertTrue(Files.isRegularFile(configFile));

        JsonObject json = JsonParser.parseString(Files.readString(configFile, StandardCharsets.UTF_8))
                .getAsJsonObject();
        assertEquals(1, json.get("isFirstTime").getAsInt());
        assertTrue(json.get("boundFolders").isJsonArray());
        assertEquals(0, json.getAsJsonArray("boundFolders").size());
    }

    @Test
    void setFirstTimePersistsZeroAndOne() throws IOException {
        ConfigManager manager = ConfigManager.inDirectory(tempDir);
        assertTrue(manager.isFirstTime());

        manager.setFirstTime(false);
        assertFalse(manager.isFirstTime());

        JsonObject json = JsonParser.parseString(Files.readString(manager.getConfigFile(), StandardCharsets.UTF_8))
                .getAsJsonObject();
        assertEquals(0, json.get("isFirstTime").getAsInt());

        // 以新實例重讀驗證持久化
        ConfigManager reloaded = ConfigManager.inDirectory(tempDir);
        assertFalse(reloaded.isFirstTime());

        reloaded.setFirstTime(true);
        assertTrue(manager.isFirstTime());
    }

    @Test
    void addBoundFolderNormalizesDeduplicatesAndOnlyUpgradesFalseToTrue() throws IOException {
        Path realFolder = Files.createDirectories(tempDir.resolve("MyPictures"));
        Path subDir = Files.createDirectories(realFolder.resolve("Sub"));
        ConfigManager manager = ConfigManager.inDirectory(tempDir.resolve("cfg"));

        // 首次加入：includeSubfolders = false
        assertTrue(manager.addBoundFolder(realFolder.toString(), false));
        assertEquals(1, manager.getBoundFolders().size());
        assertEquals(ScanScope.CURRENT_FOLDER_ONLY, manager.getBoundFolders().get(0).getScanScope());

        // 相同路徑（含不同斜線、..、大小寫變化）以 false 再次加入 -> 不重複、不變更
        String messyPath = subDir.toString().toUpperCase().replace('\\', '/') + "/../";
        assertFalse(manager.addBoundFolder(messyPath, false));
        assertEquals(1, manager.getBoundFolders().size());
        assertEquals(ScanScope.CURRENT_FOLDER_ONLY, manager.getBoundFolders().get(0).getScanScope());

        // 相同路徑以 true 再次加入 -> 升級為 INCLUDE_SUBFOLDERS（false -> true）
        assertTrue(manager.addBoundFolder(messyPath, true));
        assertEquals(1, manager.getBoundFolders().size());
        assertEquals(ScanScope.INCLUDE_SUBFOLDERS, manager.getBoundFolders().get(0).getScanScope());
        assertEquals(realFolder.toRealPath().toString(), manager.getBoundFolders().get(0).getFolderPath());

        // 已為 true 時，再以 false 加入 -> 不降級、不變更
        assertFalse(manager.addBoundFolder(realFolder.toString(), false));
        assertEquals(1, manager.getBoundFolders().size());
        assertEquals(ScanScope.INCLUDE_SUBFOLDERS, manager.getBoundFolders().get(0).getScanScope());

        // 已為 true 時，再以 true 加入 -> 不重複、不變更
        assertFalse(manager.addBoundFolder(realFolder.toString(), true));
        assertEquals(1, manager.getBoundFolders().size());

        // 確認 JSON 結構與鍵名符合 architecture.md 2.5
        JsonObject root = JsonParser.parseString(Files.readString(manager.getConfigFile(), StandardCharsets.UTF_8))
                .getAsJsonObject();
        JsonArray boundFolders = root.getAsJsonArray("boundFolders");
        assertEquals(1, boundFolders.size());
        JsonObject first = boundFolders.get(0).getAsJsonObject();
        assertEquals(realFolder.toRealPath().toString(), first.get("path").getAsString());
        assertTrue(first.get("includeSubfolders").getAsBoolean());
    }

    @Test
    void addBoundFolderSupportsNonExistentPathAndStillDeduplicates() {
        ConfigManager manager = ConfigManager.inDirectory(tempDir.resolve("cfg"));
        String unmounted = tempDir.resolve("UnmountedDrive").resolve("Album").toString();

        assertTrue(manager.addBoundFolder(unmounted + "\\", false));
        assertFalse(manager.addBoundFolder(unmounted.toLowerCase(), false));
        assertTrue(manager.addBoundFolder(unmounted.toUpperCase(), true));

        List<FolderBinding> bindings = manager.getBoundFolders();
        assertEquals(1, bindings.size());
        assertEquals(ScanScope.INCLUDE_SUBFOLDERS, bindings.get(0).getScanScope());
    }

    @Test
    void addBoundFolderRejectsBlankPath() {
        ConfigManager manager = ConfigManager.inDirectory(tempDir);
        assertThrows(IllegalArgumentException.class, () -> manager.addBoundFolder("   ", true));
        assertThrows(IllegalArgumentException.class, () -> manager.addBoundFolder((String) null, false));
    }

    @Test
    void saveAndLoadSettingsAllowsExplicitEditingAndDeduplicatesInput() throws IOException {
        Path folderA = Files.createDirectories(tempDir.resolve("FolderA"));
        Path folderB = Files.createDirectories(tempDir.resolve("FolderB"));
        ConfigManager manager = ConfigManager.inDirectory(tempDir.resolve("cfg"));

        AppSettings toSave = new AppSettings(false, List.of(
                new FolderBinding(folderA.toString(), ScanScope.CURRENT_FOLDER_ONLY),
                new FolderBinding(folderA.toString().toUpperCase() + "\\.", ScanScope.INCLUDE_SUBFOLDERS),
                new FolderBinding(folderB.toString(), ScanScope.CURRENT_FOLDER_ONLY)));
        manager.saveSettings(toSave);

        AppSettings loaded = manager.loadSettings();
        assertFalse(loaded.isFirstTime());
        assertEquals(2, loaded.getBoundFolders().size());
        assertEquals(folderA.toRealPath().toString(), loaded.getBoundFolders().get(0).getFolderPath());
        assertEquals(ScanScope.INCLUDE_SUBFOLDERS, loaded.getBoundFolders().get(0).getScanScope());
        assertEquals(folderB.toRealPath().toString(), loaded.getBoundFolders().get(1).getFolderPath());
        assertEquals(ScanScope.CURRENT_FOLDER_ONLY, loaded.getBoundFolders().get(1).getScanScope());

        // 使用者於設定畫面明確降級或移除資料夾時，saveSettings 應忠實保存
        manager.saveSettings(new AppSettings(false, List.of(
                new FolderBinding(folderA.toString(), ScanScope.CURRENT_FOLDER_ONLY))));
        AppSettings edited = manager.loadSettings();
        assertEquals(1, edited.getBoundFolders().size());
        assertEquals(ScanScope.CURRENT_FOLDER_ONLY, edited.getBoundFolders().get(0).getScanScope());
    }

    @Test
    void malformedJsonIsBackedUpAndRecreatedWithDefaults() throws IOException {
        Path dir = tempDir.resolve("corrupt");
        Files.createDirectories(dir);
        Path configFile = dir.resolve(ConfigManager.CONFIG_FILE_NAME);
        Files.writeString(configFile, "{ not valid json", StandardCharsets.UTF_8);

        ConfigManager manager = new ConfigManager(configFile);
        AppSettings settings = manager.loadSettings();

        assertTrue(settings.isFirstTime());
        assertTrue(settings.getBoundFolders().isEmpty());

        try (Stream<Path> files = Files.list(dir)) {
            long backupCount = files
                    .filter(p -> p.getFileName().toString().startsWith("config.json.corrupt-"))
                    .count();
            assertEquals(1, backupCount, "Corrupted config must be backed up instead of deleted");
        }
    }
}
