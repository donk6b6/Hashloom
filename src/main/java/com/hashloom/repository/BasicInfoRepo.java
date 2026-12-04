package com.hashloom.repository;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * BasicInfo 資料表存取（architecture.md 2.1）。
 *
 * <p>[v2 修正] 新增一律使用 {@code INSERT OR IGNORE}：ImageHash (PK) 或 FilePath (UNIQUE) 衝突時略過，
 * 絕不重置既有 Status，亦不觸發外鍵級聯刪除既有標籤與快取向量。嚴禁使用 {@code INSERT OR REPLACE}。</p>
 *
 * <p>DateCreate 以 epoch 毫秒（INTEGER）儲存，與 {@link LocalDateTime} 依系統時區互轉。</p>
 */
public class BasicInfoRepo {

    static final String INSERT_OR_IGNORE_SQL = """
            INSERT OR IGNORE INTO BasicInfo
                (ImageHash, dHash, pHash, FilePath, DateCreate, Length, Width, Status)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)""";

    private static final String SELECT_COLUMNS =
            "SELECT ImageHash, dHash, pHash, FilePath, DateCreate, Length, Width, Status FROM BasicInfo";

    private final SQLiteConnection sqliteConnection;

    public BasicInfoRepo(SQLiteConnection sqliteConnection) {
        this.sqliteConnection = Objects.requireNonNull(sqliteConnection, "sqliteConnection must not be null");
    }

    // ------------------------------------------------------------------ insert (INSERT OR IGNORE)

    /**
     * @return true 表示實際新增；false 表示 ImageHash 或 FilePath 已存在而略過（既有紀錄維持不變）
     */
    public boolean insertIgnore(ImageInfo imageInfo) {
        return sqliteConnection.withConnection(connection -> insertIgnore(connection, imageInfo));
    }

    public boolean insertIgnore(Connection connection, ImageInfo imageInfo) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_OR_IGNORE_SQL)) {
            bindInsert(statement, imageInfo);
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * 於單一交易內批次 INSERT OR IGNORE。
     *
     * @return 實際新增筆數
     */
    public int insertIgnoreAll(Collection<ImageInfo> images) {
        Objects.requireNonNull(images, "images must not be null");
        if (images.isEmpty()) {
            return 0;
        }
        return sqliteConnection.inTransaction(connection -> {
            int inserted = 0;
            try (PreparedStatement statement = connection.prepareStatement(INSERT_OR_IGNORE_SQL)) {
                for (ImageInfo image : images) {
                    bindInsert(statement, image);
                    inserted += statement.executeUpdate();
                }
            }
            return inserted;
        });
    }

    // ------------------------------------------------------------------ queries

    public Optional<ImageInfo> findByImageHash(String imageHash) {
        SqlSupport.requireText(imageHash, "imageHash");
        return sqliteConnection.withConnection(connection ->
                querySingle(connection, SELECT_COLUMNS + " WHERE ImageHash = ?", imageHash));
    }

    /**
     * 依指定 ImageHash 集合分批查詢圖片基本資料（供 Sort 篩選結果排序，避免大量參數超過 SQLite 上限）。
     */
    public List<ImageInfo> findByImageHashes(Collection<String> imageHashes) {
        Objects.requireNonNull(imageHashes, "imageHashes must not be null");
        List<List<String>> chunks = SqlSupport.distinctChunks(imageHashes);
        if (chunks.isEmpty()) {
            return List.of();
        }
        return sqliteConnection.withConnection(connection -> {
            List<ImageInfo> results = new ArrayList<>();
            for (List<String> chunk : chunks) {
                String sql = SELECT_COLUMNS + " WHERE ImageHash IN ("
                        + SqlSupport.placeholders(chunk.size()) + ") ORDER BY rowid";
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    for (int index = 0; index < chunk.size(); index++) {
                        statement.setString(index + 1, chunk.get(index));
                    }
                    results.addAll(readAll(statement));
                }
            }
            return results;
        });
    }

    public Optional<ImageInfo> findByFilePath(String filePath) {
        SqlSupport.requireText(filePath, "filePath");
        return sqliteConnection.withConnection(connection ->
                querySingle(connection, SELECT_COLUMNS + " WHERE FilePath = ?", filePath));
    }

    public boolean existsByFilePath(String filePath) {
        SqlSupport.requireText(filePath, "filePath");
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT EXISTS (SELECT 1 FROM BasicInfo WHERE FilePath = ?)")) {
                statement.setString(1, filePath);
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next() && resultSet.getInt(1) == 1;
                }
            }
        });
    }

    /**
     * 取得所有已匯入 FilePath（供匯入／增量掃描前一次性過濾既有檔案，省去重複 I/O 與雜湊計算）。
     */
    public Set<String> findAllFilePaths() {
        return sqliteConnection.withConnection(connection -> {
            Set<String> paths = new HashSet<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT FilePath FROM BasicInfo");
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    paths.add(resultSet.getString(1));
                }
            }
            return paths;
        });
    }

    public List<ImageInfo> findByStatus(ImageStatus status) {
        Objects.requireNonNull(status, "status must not be null");
        return sqliteConnection.withConnection(connection ->
                queryList(connection, SELECT_COLUMNS + " WHERE Status = ? ORDER BY rowid", status.getValue()));
    }

    /**
     * 依插入順序取指定狀態之前 limit 筆（供背景排程 micro-batch 撈取）。
     */
    public List<ImageInfo> findByStatus(ImageStatus status, int limit) {
        Objects.requireNonNull(status, "status must not be null");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    SELECT_COLUMNS + " WHERE Status = ? ORDER BY rowid LIMIT ?")) {
                statement.setString(1, status.getValue());
                statement.setInt(2, limit);
                return readAll(statement);
            }
        });
    }

    public List<ImageInfo> findAll() {
        return sqliteConnection.withConnection(connection ->
                queryList(connection, SELECT_COLUMNS + " ORDER BY rowid"));
    }

    public boolean isEmpty() {
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT EXISTS (SELECT 1 FROM BasicInfo)");
                 ResultSet resultSet = statement.executeQuery()) {
                return !resultSet.next() || resultSet.getInt(1) == 0;
            }
        });
    }

    public long count() {
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM BasicInfo");
                 ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getLong(1) : 0L;
            }
        });
    }

    public long countByStatus(ImageStatus status) {
        Objects.requireNonNull(status, "status must not be null");
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COUNT(*) FROM BasicInfo WHERE Status = ?")) {
                statement.setString(1, status.getValue());
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next() ? resultSet.getLong(1) : 0L;
                }
            }
        });
    }

    // ------------------------------------------------------------------ status updates

    public boolean updateStatus(String imageHash, ImageStatus status) {
        return sqliteConnection.withConnection(connection -> updateStatus(connection, imageHash, status));
    }

    public boolean updateStatus(Connection connection, String imageHash, ImageStatus status) throws SQLException {
        SqlSupport.requireText(imageHash, "imageHash");
        Objects.requireNonNull(status, "status must not be null");
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE BasicInfo SET Status = ? WHERE ImageHash = ?")) {
            statement.setString(1, status.getValue());
            statement.setString(2, imageHash);
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * 於單一交易內批次更新多張圖片狀態。
     *
     * @return 實際更新筆數
     */
    public int updateStatusAll(Collection<String> imageHashes, ImageStatus status) {
        Objects.requireNonNull(imageHashes, "imageHashes must not be null");
        Objects.requireNonNull(status, "status must not be null");
        List<List<String>> chunks = SqlSupport.distinctChunks(imageHashes);
        if (chunks.isEmpty()) {
            return 0;
        }
        return sqliteConnection.inTransaction(connection -> {
            int updated = 0;
            for (List<String> chunk : chunks) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE BasicInfo SET Status = ? WHERE ImageHash IN ("
                                + SqlSupport.placeholders(chunk.size()) + ")")) {
                    statement.setString(1, status.getValue());
                    for (int index = 0; index < chunk.size(); index++) {
                        statement.setString(index + 2, chunk.get(index));
                    }
                    updated += statement.executeUpdate();
                }
            }
            return updated;
        });
    }

    /**
     * 將所有 currentStatus 之圖片轉為 nextStatus（例：新增全域標籤時僅 done -> need update，保護 not yet 新圖）。
     *
     * @return 實際更新筆數
     */
    public int updateStatusWhereCurrent(ImageStatus currentStatus, ImageStatus nextStatus) {
        return sqliteConnection.withConnection(connection ->
                updateStatusWhereCurrent(connection, currentStatus, nextStatus));
    }

    public int updateStatusWhereCurrent(Connection connection, ImageStatus currentStatus, ImageStatus nextStatus)
            throws SQLException {
        Objects.requireNonNull(currentStatus, "currentStatus must not be null");
        Objects.requireNonNull(nextStatus, "nextStatus must not be null");
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE BasicInfo SET Status = ? WHERE Status = ?")) {
            statement.setString(1, nextStatus.getValue());
            statement.setString(2, currentStatus.getValue());
            return statement.executeUpdate();
        }
    }

    // ------------------------------------------------------------------ delete

    /**
     * 刪除圖片紀錄；ImageEmbedding 與 ImageTag 依外鍵 ON DELETE CASCADE 一併移除。
     */
    public boolean deleteByImageHash(String imageHash) {
        return sqliteConnection.withConnection(connection -> deleteByImageHash(connection, imageHash));
    }

    public boolean deleteByImageHash(Connection connection, String imageHash) throws SQLException {
        SqlSupport.requireText(imageHash, "imageHash");
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM BasicInfo WHERE ImageHash = ?")) {
            statement.setString(1, imageHash);
            return statement.executeUpdate() > 0;
        }
    }

    // ------------------------------------------------------------------ mapping

    private static void bindInsert(PreparedStatement statement, ImageInfo image) throws SQLException {
        Objects.requireNonNull(image, "imageInfo must not be null");
        SqlSupport.requireText(image.getImageHash(), "imageHash");
        SqlSupport.requireText(image.getFilePath(), "filePath");
        if (image.getDateCreate() == null) {
            throw new IllegalArgumentException("dateCreate must not be null (BasicInfo.DateCreate is NOT NULL)");
        }
        if (image.getLength() < 0 || image.getWidth() < 0) {
            throw new IllegalArgumentException("length and width must not be negative");
        }
        statement.setString(1, image.getImageHash());
        setNullableString(statement, 2, image.getDHash());
        setNullableString(statement, 3, image.getPHash());
        statement.setString(4, image.getFilePath());
        statement.setLong(5, toEpochMillis(image.getDateCreate()));
        statement.setInt(6, image.getLength());
        statement.setInt(7, image.getWidth());
        statement.setString(8, image.getStatus().getValue());
    }

    private static void setNullableString(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.VARCHAR);
        } else {
            statement.setString(index, value);
        }
    }

    private static Optional<ImageInfo> querySingle(Connection connection, String sql, String parameter)
            throws SQLException {
        List<ImageInfo> rows = queryList(connection, sql, parameter);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private static List<ImageInfo> queryList(Connection connection, String sql, String... parameters)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                statement.setString(index + 1, parameters[index]);
            }
            return readAll(statement);
        }
    }

    private static List<ImageInfo> readAll(PreparedStatement statement) throws SQLException {
        List<ImageInfo> rows = new ArrayList<>();
        try (ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                rows.add(mapRow(resultSet));
            }
        }
        return rows;
    }

    private static ImageInfo mapRow(ResultSet resultSet) throws SQLException {
        return new ImageInfo(
                resultSet.getString("ImageHash"),
                resultSet.getString("dHash"),
                resultSet.getString("pHash"),
                resultSet.getString("FilePath"),
                fromEpochMillis(resultSet.getLong("DateCreate")),
                resultSet.getInt("Length"),
                resultSet.getInt("Width"),
                ImageStatus.fromValue(resultSet.getString("Status")));
    }

    static long toEpochMillis(LocalDateTime dateTime) {
        return dateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    static LocalDateTime fromEpochMillis(long epochMillis) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault());
    }
}
