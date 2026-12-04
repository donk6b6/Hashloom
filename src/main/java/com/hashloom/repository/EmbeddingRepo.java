package com.hashloom.repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * ImageEmbedding 資料表存取（architecture.md 2.2）：快取 SigLIP 2 Vision Encoder 輸出之 float32 圖片特徵向量（BLOB）。
 * 新增／更新採 {@code ON CONFLICT(ImageHash) DO UPDATE}，不使用 {@code INSERT OR REPLACE}。
 */
public class EmbeddingRepo {

    static final String UPSERT_SQL = """
            INSERT INTO ImageEmbedding (ImageHash, Vector)
            VALUES (?, ?)
            ON CONFLICT(ImageHash) DO UPDATE
            SET Vector = excluded.Vector""";

    private final SQLiteConnection sqliteConnection;

    public EmbeddingRepo(SQLiteConnection sqliteConnection) {
        this.sqliteConnection = Objects.requireNonNull(sqliteConnection, "sqliteConnection must not be null");
    }

    // ------------------------------------------------------------------ upsert

    public void upsert(String imageHash, float[] vector) {
        sqliteConnection.withConnection(connection -> {
            upsert(connection, imageHash, vector);
            return null;
        });
    }

    public void upsert(Connection connection, String imageHash, float[] vector) throws SQLException {
        SqlSupport.requireText(imageHash, "imageHash");
        byte[] blob = VectorCodec.encode(vector);
        try (PreparedStatement statement = connection.prepareStatement(UPSERT_SQL)) {
            statement.setString(1, imageHash);
            statement.setBytes(2, blob);
            statement.executeUpdate();
        }
    }

    /**
     * 於單一交易內批次新增／更新圖片向量（ImageHash -> float32 向量）。
     */
    public void upsertAll(Map<String, float[]> vectorsByImageHash) {
        Objects.requireNonNull(vectorsByImageHash, "vectorsByImageHash must not be null");
        if (vectorsByImageHash.isEmpty()) {
            return;
        }
        sqliteConnection.inTransaction(connection -> {
            for (Map.Entry<String, float[]> entry : vectorsByImageHash.entrySet()) {
                upsert(connection, entry.getKey(), entry.getValue());
            }
            return null;
        });
    }

    // ------------------------------------------------------------------ queries

    public Optional<float[]> findByImageHash(String imageHash) {
        SqlSupport.requireText(imageHash, "imageHash");
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT Vector FROM ImageEmbedding WHERE ImageHash = ?")) {
                statement.setString(1, imageHash);
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next()
                            ? Optional.of(VectorCodec.decode(resultSet.getBytes(1)))
                            : Optional.empty();
                }
            }
        });
    }

    /**
     * 批次查詢；缺少快取向量之 ImageHash 不會出現在結果中（供階段三偵測並降級為 not yet）。
     */
    public Map<String, float[]> findByImageHashes(Collection<String> imageHashes) {
        List<List<String>> chunks = SqlSupport.distinctChunks(imageHashes);
        if (chunks.isEmpty()) {
            return Map.of();
        }
        return sqliteConnection.withConnection(connection -> {
            Map<String, float[]> vectors = new LinkedHashMap<>();
            for (List<String> chunk : chunks) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT ImageHash, Vector FROM ImageEmbedding WHERE ImageHash IN ("
                                + SqlSupport.placeholders(chunk.size()) + ")")) {
                    for (int index = 0; index < chunk.size(); index++) {
                        statement.setString(index + 1, chunk.get(index));
                    }
                    try (ResultSet resultSet = statement.executeQuery()) {
                        while (resultSet.next()) {
                            vectors.put(resultSet.getString(1), VectorCodec.decode(resultSet.getBytes(2)));
                        }
                    }
                }
            }
            return vectors;
        });
    }

    public boolean exists(String imageHash) {
        SqlSupport.requireText(imageHash, "imageHash");
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT EXISTS (SELECT 1 FROM ImageEmbedding WHERE ImageHash = ?)")) {
                statement.setString(1, imageHash);
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next() && resultSet.getInt(1) == 1;
                }
            }
        });
    }

    // ------------------------------------------------------------------ delete

    public boolean deleteByImageHash(String imageHash) {
        SqlSupport.requireText(imageHash, "imageHash");
        return sqliteConnection.withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM ImageEmbedding WHERE ImageHash = ?")) {
                statement.setString(1, imageHash);
                return statement.executeUpdate() > 0;
            }
        });
    }

    /**
     * @return 實際刪除筆數
     */
    public int deleteByImageHashes(Collection<String> imageHashes) {
        List<List<String>> chunks = SqlSupport.distinctChunks(imageHashes);
        if (chunks.isEmpty()) {
            return 0;
        }
        return sqliteConnection.inTransaction(connection -> {
            int deleted = 0;
            for (List<String> chunk : chunks) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM ImageEmbedding WHERE ImageHash IN ("
                                + SqlSupport.placeholders(chunk.size()) + ")")) {
                    for (int index = 0; index < chunk.size(); index++) {
                        statement.setString(index + 1, chunk.get(index));
                    }
                    deleted += statement.executeUpdate();
                }
            }
            return deleted;
        });
    }
}
