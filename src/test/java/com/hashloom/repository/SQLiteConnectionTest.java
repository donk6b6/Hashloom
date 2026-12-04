package com.hashloom.repository;

import com.hashloom.model.ImageStatus;
import com.hashloom.model.TagInfo;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驗證 SQLiteConnection：檔案位置注入、每條連線之 PRAGMA、四張資料表 DDL、CHECK 約束、索引與外鍵級聯刪除。
 */
class SQLiteConnectionTest extends SQLiteTestSupport {

    @Test
    void databaseFileIsCreatedInInjectedDirectoryOnly() {
        assertEquals(tempDir.resolve("data").resolve(SQLiteConnection.DATABASE_FILE_NAME).toAbsolutePath(),
                sqlite.getDatabaseFile());
        assertTrue(Files.isRegularFile(sqlite.getDatabaseFile()));
    }

    @Test
    void defaultLocationResolvesToLocalAppDataHashloomWithoutTouchingDisk() {
        SQLiteConnection defaultConnection = new SQLiteConnection();
        assertEquals(AppDataDirectory.resolveDefault().resolve("hashloom.db"), defaultConnection.getDatabaseFile());
        assertTrue(defaultConnection.getDatabaseFile().getParent().endsWith("Hashloom"));
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            assertTrue(defaultConnection.getDatabaseFile().startsWith(java.nio.file.Path.of(localAppData)));
        }
    }

    @Test
    void everyNewConnectionAppliesRequiredPragmas() throws SQLException {
        for (int attempt = 0; attempt < 3; attempt++) {
            try (Connection connection = sqlite.openConnection()) {
                assertEquals("wal", pragmaText(connection, "journal_mode").toLowerCase());
                assertEquals(1L, pragmaLong(connection, "foreign_keys"), "foreign_keys must be ON");
                assertEquals(5000L, pragmaLong(connection, "busy_timeout"));
                assertEquals(1L, pragmaLong(connection, "synchronous"), "synchronous must be NORMAL (1)");
            }
        }
        // 另一個 SQLiteConnection 實例（同一檔案）亦須套用
        try (Connection connection = new SQLiteConnection(sqlite.getDatabaseFile()).openConnection()) {
            assertEquals("wal", pragmaText(connection, "journal_mode").toLowerCase());
            assertEquals(1L, pragmaLong(connection, "foreign_keys"));
        }
    }

    @Test
    void schemaCreatesFourTablesAndIndexesIdempotently() throws SQLException {
        new SQLiteConnection(sqlite.getDatabaseFile()).initialize(); // 重複初始化無副作用
        try (Connection connection = sqlite.openConnection()) {
            Set<String> tables = names(connection, "table");
            assertTrue(tables.containsAll(Set.of("BasicInfo", "ImageEmbedding", "TagDef", "ImageTag")), tables.toString());
            Set<String> indexes = names(connection, "index");
            assertTrue(indexes.containsAll(Set.of(
                    "idx_basicinfo_filepath", "idx_basicinfo_status", "idx_basicinfo_datecreate",
                    "idx_imagetag_tagid_ismatch")), indexes.toString());
            String foreignKeys = foreignKeyActions(connection, "ImageTag");
            assertTrue(foreignKeys.contains("BasicInfo:CASCADE"), foreignKeys);
            assertTrue(foreignKeys.contains("TagDef:CASCADE"), foreignKeys);
            assertTrue(foreignKeyActions(connection, "ImageEmbedding").contains("BasicInfo:CASCADE"));
        }
    }

    @Test
    void deletingBasicInfoCascadesToEmbeddingAndImageTag() {
        basicInfoRepo.insertIgnore(image("h1", ImageStatus.DONE));
        basicInfoRepo.insertIgnore(image("h2", ImageStatus.DONE));
        TagInfo tag = tagDefRepo.insertTag("sea", false).orElseThrow();
        embeddingRepo.upsert("h1", new float[]{0.1f, 0.2f});
        embeddingRepo.upsert("h2", new float[]{0.3f, 0.4f});
        imageTagRepo.upsertBackgroundBatch(List.of(
                new ImageTagMatch("h1", tag.getTagId(), true),
                new ImageTagMatch("h2", tag.getTagId(), false)));

        assertTrue(basicInfoRepo.deleteByImageHash("h1"));

        assertEquals(0, countRows("SELECT COUNT(*) FROM ImageEmbedding WHERE ImageHash = ?", "h1"));
        assertEquals(0, countRows("SELECT COUNT(*) FROM ImageTag WHERE ImageHash = ?", "h1"));
        assertEquals(1, countRows("SELECT COUNT(*) FROM ImageEmbedding WHERE ImageHash = ?", "h2"));
        assertEquals(1, countRows("SELECT COUNT(*) FROM ImageTag WHERE ImageHash = ?", "h2"));
    }

    @Test
    void deletingTagDefCascadesToImageTag() throws SQLException {
        basicInfoRepo.insertIgnore(image("h1", ImageStatus.DONE));
        TagInfo keep = tagDefRepo.insertTag("keep", false).orElseThrow();
        TagInfo drop = tagDefRepo.insertTag("drop", false).orElseThrow();
        imageTagRepo.upsertBackgroundBatch(List.of(
                new ImageTagMatch("h1", keep.getTagId(), true),
                new ImageTagMatch("h1", drop.getTagId(), true)));

        executeRaw("DELETE FROM TagDef WHERE TagId = ?", drop.getTagId());

        assertEquals(List.of(keep.getTagId()),
                imageTagRepo.findByImageHash("h1").stream().map(info -> info.getTagId()).toList());
    }

    @Test
    void foreignKeysAreEnforcedForChildTables() {
        assertThrows(RepositoryException.class, () -> embeddingRepo.upsert("missing", new float[]{1f}));
        TagInfo tag = tagDefRepo.insertTag("cat", false).orElseThrow();
        assertThrows(RepositoryException.class, () -> imageTagRepo.updateManual("missing", tag.getTagId(), true));
    }

    @Test
    void checkConstraintsRejectInvalidValues() throws SQLException {
        assertThrows(SQLException.class, () -> executeRaw(
                "INSERT INTO BasicInfo (ImageHash, FilePath, DateCreate, Length, Width, Status) VALUES (?,?,?,?,?,?)",
                "bad", "C:\\bad.jpg", 0L, 1, 1, "processing"));
        assertThrows(SQLException.class, () -> executeRaw(
                "INSERT INTO TagDef (TagName, IsDefault) VALUES (?, ?)", "tag", 2));
        assertThrows(SQLException.class, () -> executeRaw(
                "INSERT INTO TagDef (TagName, IsDefault) VALUES (?, ?)", "  padded  ", 0));

        basicInfoRepo.insertIgnore(image("h1", ImageStatus.NOT_YET));
        TagInfo tag = tagDefRepo.insertTag("dog", false).orElseThrow();
        assertThrows(SQLException.class, () -> executeRaw(
                "INSERT INTO ImageTag (ImageHash, TagId, IsMatch, IsManual) VALUES (?,?,?,?)", "h1", tag.getTagId(), 2, 0));
        assertThrows(SQLException.class, () -> executeRaw(
                "INSERT INTO ImageTag (ImageHash, TagId, IsMatch, IsManual) VALUES (?,?,?,?)", "h1", tag.getTagId(), 1, 5));
    }

    @Test
    void failedTransactionRollsBackEveryStatement() {
        assertThrows(RepositoryException.class, () -> sqlite.inTransaction(connection -> {
            basicInfoRepo.insertIgnore(connection, image("tx1", ImageStatus.NOT_YET));
            throw new SQLException("boom");
        }));
        assertTrue(basicInfoRepo.findByImageHash("tx1").isEmpty());
    }

    @Test
    void sqliteConnectionDoesNotDependOnAnyRepository() {
        Set<Class<?>> forbidden = Set.of(TagDefRepo.class, BasicInfoRepo.class, ImageTagRepo.class, EmbeddingRepo.class);
        List<Class<?>> referenced = new ArrayList<>();
        for (Field field : SQLiteConnection.class.getDeclaredFields()) {
            referenced.add(field.getType());
        }
        for (Method method : SQLiteConnection.class.getDeclaredMethods()) {
            referenced.add(method.getReturnType());
            referenced.addAll(List.of(method.getParameterTypes()));
        }
        for (Constructor<?> constructor : SQLiteConnection.class.getDeclaredConstructors()) {
            referenced.addAll(List.of(constructor.getParameterTypes()));
        }
        for (Class<?> type : referenced) {
            assertFalse(forbidden.contains(type), "SQLiteConnection must not depend on " + type.getSimpleName());
        }
        for (String ddl : SQLiteConnection.SCHEMA_DDL) {
            assertFalse(ddl.toUpperCase().contains("INSERT"), "DDL must not seed data (TagUpdate owns default tags)");
        }
    }

    @Test
    void repositorySqlNeverUsesInsertOrReplace() throws IllegalAccessException {
        for (Class<?> repo : List.of(BasicInfoRepo.class, TagDefRepo.class, ImageTagRepo.class, EmbeddingRepo.class)) {
            for (Field field : repo.getDeclaredFields()) {
                if (field.getType() == String.class && java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    field.setAccessible(true);
                    String sql = ((String) field.get(null)).toUpperCase().replaceAll("\\s+", " ");
                    assertFalse(sql.contains("OR REPLACE"), repo.getSimpleName() + "." + field.getName());
                }
            }
        }
        assertTrue(BasicInfoRepo.INSERT_OR_IGNORE_SQL.startsWith("INSERT OR IGNORE INTO BasicInfo"));
        assertTrue(ImageTagRepo.BACKGROUND_UPSERT_SQL.replaceAll("\\s+", " ").contains(
                "ON CONFLICT(ImageHash, TagId) DO UPDATE SET IsMatch = excluded.IsMatch WHERE ImageTag.IsManual = 0"));
    }

    private static String pragmaText(Connection connection, String pragma) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("PRAGMA " + pragma)) {
            assertTrue(resultSet.next());
            return resultSet.getString(1);
        }
    }

    private static long pragmaLong(Connection connection, String pragma) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("PRAGMA " + pragma)) {
            assertTrue(resultSet.next());
            return resultSet.getLong(1);
        }
    }

    private static Set<String> names(Connection connection, String type) throws SQLException {
        Set<String> names = new java.util.HashSet<>();
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type = '" + type + "'")) {
            while (resultSet.next()) {
                names.add(resultSet.getString(1));
            }
        }
        return names;
    }

    private static String foreignKeyActions(Connection connection, String table) throws SQLException {
        StringBuilder builder = new StringBuilder();
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("PRAGMA foreign_key_list(" + table + ")")) {
            while (resultSet.next()) {
                builder.append(resultSet.getString("table")).append(':')
                        .append(resultSet.getString("on_delete")).append(';');
            }
        }
        return builder.toString();
    }
}
