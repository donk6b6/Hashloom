package com.hashloom.repository;

import com.hashloom.model.TagInfo;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * TagDef 資料表存取（architecture.md 2.3）。
 *
 * <ul>
 *   <li>TagName 寫入前一律去首尾空白（{@link String#strip()}），空字串拒絕寫入。</li>
 *   <li>TagName 具 {@code COLLATE NOCASE} 唯一性；重複名稱（不分大小寫）以 {@code ON CONFLICT(TagName) DO NOTHING} 略過。</li>
 *   <li>新增標籤之 TextVector 一律為 NULL，由背景排程階段一補算後回寫。</li>
 * </ul>
 */
public class TagDefRepo {

    static final String INSERT_SQL = """
            INSERT INTO TagDef (TagName, TextVector, IsDefault)
            VALUES (?, NULL, ?)
            ON CONFLICT (TagName) DO NOTHING""";

    private static final String SELECT_COLUMNS = "SELECT TagId, TagName, IsDefault FROM TagDef";

    private final SQLiteConnection sqliteConnection;

    public TagDefRepo(SQLiteConnection sqliteConnection) {
        this.sqliteConnection = Objects.requireNonNull(sqliteConnection, "sqliteConnection must not be null");
    }

    /**
     * 去除首尾空白並驗證非空；供 Service 層於寫入前預先檢查。
     */
    public static String normalizeTagName(String tagName) {
        if (tagName == null) {
            throw new IllegalArgumentException("tagName must not be null");
        }
        String normalized = tagName.strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("tagName must not be blank");
        }
        return normalized;
    }

    // ------------------------------------------------------------------ insert

    /**
     * 新增全域標籤（TextVector = NULL）。
     *
     * @return 新建立之標籤；若名稱（不分大小寫、去首尾空白後）已存在則回傳 empty
     */
    public Optional<TagInfo> insertTag(String tagName, boolean isDefault) {
        return sqliteConnection.withConnection(connection -> insertTag(connection, tagName, isDefault));
    }

    public Optional<TagInfo> insertTag(Connection connection, String tagName, boolean isDefault) throws SQLException {
        String normalized = normalizeTagName(tagName);
        try (PreparedStatement statement = connection.prepareStatement(INSERT_SQL)) {
            statement.setString(1, normalized);
            statement.setInt(2, isDefault ? 1 : 0);
            if (statement.executeUpdate() == 0) {
                return Optional.empty();
            }
        }
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT last_insert_rowid()")) {
            resultSet.next();
            return Optional.of(new TagInfo(resultSet.getInt(1), normalized, isDefault));
        }
    }

    // ------------------------------------------------------------------ queries

    public List<TagInfo> findAll() {
        return sqliteConnection.withConnection(connection -> queryList(connection, SELECT_COLUMNS + " ORDER BY TagId"));
    }

    /**
     * 依名稱查詢（去首尾空白、不分大小寫）。
     */
    public Optional<TagInfo> findByName(String tagName) {
        String normalized = normalizeTagName(tagName);
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_COLUMNS + " WHERE TagName = ?")) {
                statement.setString(1, normalized);
                List<TagInfo> rows = readAll(statement);
                return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
            }
        });
    }

    public boolean existsByName(String tagName) {
        return findByName(tagName).isPresent();
    }

    public boolean isEmpty() {
        return sqliteConnection.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SELECT EXISTS (SELECT 1 FROM TagDef)")) {
                return !resultSet.next() || resultSet.getInt(1) == 0;
            }
        });
    }

    /**
     * 查詢 TextVector IS NULL 之標籤（背景排程階段一缺漏文字向量補算）。
     */
    public List<TagInfo> findWithoutTextVector() {
        return sqliteConnection.withConnection(connection ->
                queryList(connection, SELECT_COLUMNS + " WHERE TextVector IS NULL ORDER BY TagId"));
    }

    public boolean hasTagsWithoutTextVector() {
        return sqliteConnection.withConnection(connection -> {
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery(
                         "SELECT EXISTS (SELECT 1 FROM TagDef WHERE TextVector IS NULL)")) {
                return resultSet.next() && resultSet.getInt(1) == 1;
            }
        });
    }

    /**
     * 取得所有已計算之文字向量（TagId -> float32 向量，依 TagId 排序）。
     */
    public Map<Integer, float[]> findAllTextVectors() {
        return sqliteConnection.withConnection(connection -> {
            Map<Integer, float[]> vectors = new LinkedHashMap<>();
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery(
                         "SELECT TagId, TextVector FROM TagDef WHERE TextVector IS NOT NULL ORDER BY TagId")) {
                while (resultSet.next()) {
                    vectors.put(resultSet.getInt(1), VectorCodec.decode(resultSet.getBytes(2)));
                }
            }
            return vectors;
        });
    }

    // ------------------------------------------------------------------ TextVector write-back

    /**
     * 回寫標籤文字向量。
     *
     * @return 標籤存在且已更新時為 true
     */
    public boolean updateTextVector(int tagId, float[] textVector) {
        byte[] blob = VectorCodec.encode(textVector);
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE TagDef SET TextVector = ? WHERE TagId = ?")) {
                statement.setBytes(1, blob);
                statement.setInt(2, tagId);
                return statement.executeUpdate() > 0;
            }
        });
    }

    // ------------------------------------------------------------------ mapping

    private static List<TagInfo> queryList(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            return readAll(statement);
        }
    }

    private static List<TagInfo> readAll(PreparedStatement statement) throws SQLException {
        List<TagInfo> rows = new ArrayList<>();
        try (ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                rows.add(new TagInfo(
                        resultSet.getInt("TagId"),
                        resultSet.getString("TagName"),
                        resultSet.getInt("IsDefault") == 1));
            }
        }
        return rows;
    }
}
