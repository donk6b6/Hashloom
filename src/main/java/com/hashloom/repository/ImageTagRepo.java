package com.hashloom.repository;

import com.hashloom.model.ImageTagInfo;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * ImageTag 資料表存取（architecture.md 2.4）。
 *
 * <ul>
 *   <li>手動更新（Modifier4IMG）：寫入／覆寫為 {@code IsManual = 1}。</li>
 *   <li>[v2 修正] 背景批次寫入（AITaskScheduler）：使用
 *       {@code ON CONFLICT(ImageHash, TagId) DO UPDATE SET IsMatch = excluded.IsMatch WHERE ImageTag.IsManual = 0}，
 *       絕不覆蓋使用者手動標記。嚴禁使用 {@code INSERT OR REPLACE}。</li>
 * </ul>
 */
public class ImageTagRepo {

    /** 背景推論防覆寫 Upsert（逐字對齊 architecture.md 2.4）。 */
    static final String BACKGROUND_UPSERT_SQL = """
            INSERT INTO ImageTag (ImageHash, TagId, IsMatch, IsManual)
            VALUES (?, ?, ?, 0)
            ON CONFLICT(ImageHash, TagId) DO UPDATE
            SET IsMatch = excluded.IsMatch
            WHERE ImageTag.IsManual = 0""";

    /** 使用者手動指定：無論既有來源為何，一律覆寫 IsMatch 並標記 IsManual = 1。 */
    static final String MANUAL_UPSERT_SQL = """
            INSERT INTO ImageTag (ImageHash, TagId, IsMatch, IsManual)
            VALUES (?, ?, ?, 1)
            ON CONFLICT(ImageHash, TagId) DO UPDATE
            SET IsMatch = excluded.IsMatch,
                IsManual = 1""";

    private static final String SELECT_JOINED = """
            SELECT it.ImageHash, it.TagId, td.TagName, it.IsMatch, it.IsManual
            FROM ImageTag it
            JOIN TagDef td ON td.TagId = it.TagId""";

    private final SQLiteConnection sqliteConnection;

    public ImageTagRepo(SQLiteConnection sqliteConnection) {
        this.sqliteConnection = Objects.requireNonNull(sqliteConnection, "sqliteConnection must not be null");
    }

    // ------------------------------------------------------------------ queries

    /**
     * 查詢單張圖片之所有標籤關聯（含標籤名稱，依 TagId 排序）。
     */
    public List<ImageTagInfo> findByImageHash(String imageHash) {
        SqlSupport.requireText(imageHash, "imageHash");
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    SELECT_JOINED + " WHERE it.ImageHash = ? ORDER BY it.TagId")) {
                statement.setString(1, imageHash);
                return readAll(statement);
            }
        });
    }

    public Optional<ImageTagInfo> find(String imageHash, int tagId) {
        SqlSupport.requireText(imageHash, "imageHash");
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    SELECT_JOINED + " WHERE it.ImageHash = ? AND it.TagId = ?")) {
                statement.setString(1, imageHash);
                statement.setInt(2, tagId);
                List<ImageTagInfo> rows = readAll(statement);
                return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
            }
        });
    }

    /**
     * 多標籤關聯查詢：回傳「同時符合（IsMatch = 1）所有指定標籤」之圖片雜湊（AND 條件）。
     * 狀態限定（Status = 'done'）由 Search 服務聯合 BasicInfoRepo 處理。
     */
    public Set<String> findImageHashesMatchingAll(Collection<Integer> tagIds) {
        Objects.requireNonNull(tagIds, "tagIds must not be null");
        List<Integer> distinct = new ArrayList<>(new LinkedHashSet<>(tagIds));
        distinct.removeIf(Objects::isNull);
        if (distinct.isEmpty()) {
            return Set.of();
        }
        if (distinct.size() > SqlSupport.MAX_IN_PARAMS) {
            throw new IllegalArgumentException("Too many tag conditions: " + distinct.size());
        }
        String sql = "SELECT ImageHash FROM ImageTag WHERE IsMatch = 1 AND TagId IN ("
                + SqlSupport.placeholders(distinct.size())
                + ") GROUP BY ImageHash HAVING COUNT(DISTINCT TagId) = ? ORDER BY ImageHash";
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                int index = 1;
                for (Integer tagId : distinct) {
                    statement.setInt(index++, tagId);
                }
                statement.setInt(index, distinct.size());
                Set<String> hashes = new LinkedHashSet<>();
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        hashes.add(resultSet.getString(1));
                    }
                }
                return hashes;
            }
        });
    }

    // ------------------------------------------------------------------ manual update (IsManual = 1)

    public void updateManual(String imageHash, int tagId, boolean isMatch) {
        sqliteConnection.withConnection(connection -> {
            updateManual(connection, imageHash, tagId, isMatch);
            return null;
        });
    }

    public void updateManual(Connection connection, String imageHash, int tagId, boolean isMatch) throws SQLException {
        SqlSupport.requireText(imageHash, "imageHash");
        try (PreparedStatement statement = connection.prepareStatement(MANUAL_UPSERT_SQL)) {
            statement.setString(1, imageHash);
            statement.setInt(2, tagId);
            statement.setInt(3, isMatch ? 1 : 0);
            statement.executeUpdate();
        }
    }

    /**
     * 於單一交易內儲存單張圖片之多個手動標籤狀態（TagId -> IsMatch）。
     */
    public void updateManualAll(String imageHash, Map<Integer, Boolean> matchesByTagId) {
        SqlSupport.requireText(imageHash, "imageHash");
        Objects.requireNonNull(matchesByTagId, "matchesByTagId must not be null");
        if (matchesByTagId.isEmpty()) {
            return;
        }
        sqliteConnection.inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(MANUAL_UPSERT_SQL)) {
                for (Map.Entry<Integer, Boolean> entry : matchesByTagId.entrySet()) {
                    statement.setString(1, imageHash);
                    statement.setInt(2, Objects.requireNonNull(entry.getKey(), "tagId must not be null"));
                    statement.setInt(3, Boolean.TRUE.equals(entry.getValue()) ? 1 : 0);
                    statement.addBatch();
                }
                statement.executeBatch();
            }
            return null;
        });
    }

    // ------------------------------------------------------------------ background batch write

    /**
     * 背景推論批次寫入（單一交易）；既有 IsManual = 1 之紀錄完全保持不變。
     *
     * @return 實際新增或更新之列數（被 IsManual 保護而略過者不計）
     */
    public int upsertBackgroundBatch(Collection<ImageTagMatch> matches) {
        Objects.requireNonNull(matches, "matches must not be null");
        if (matches.isEmpty()) {
            return 0;
        }
        return sqliteConnection.inTransaction(connection -> upsertBackgroundBatch(connection, matches));
    }

    public int upsertBackgroundBatch(Connection connection, Collection<ImageTagMatch> matches) throws SQLException {
        Objects.requireNonNull(matches, "matches must not be null");
        int affected = 0;
        try (PreparedStatement statement = connection.prepareStatement(BACKGROUND_UPSERT_SQL)) {
            for (ImageTagMatch match : matches) {
                Objects.requireNonNull(match, "match must not be null");
                statement.setString(1, match.imageHash());
                statement.setInt(2, match.tagId());
                statement.setInt(3, match.isMatch() ? 1 : 0);
                affected += statement.executeUpdate();
            }
        }
        return affected;
    }

    // ------------------------------------------------------------------ mapping

    private static List<ImageTagInfo> readAll(PreparedStatement statement) throws SQLException {
        List<ImageTagInfo> rows = new ArrayList<>();
        try (ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                rows.add(new ImageTagInfo(
                        resultSet.getString("ImageHash"),
                        resultSet.getInt("TagId"),
                        resultSet.getString("TagName"),
                        resultSet.getInt("IsMatch") == 1,
                        resultSet.getInt("IsManual") == 1));
            }
        }
        return rows;
    }
}
