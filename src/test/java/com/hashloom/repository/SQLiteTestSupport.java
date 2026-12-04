package com.hashloom.repository;

import com.hashloom.model.ImageInfo;
import com.hashloom.model.ImageStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;

/**
 * Repository 測試共用夾具：每個測試於 JUnit 暫存目錄建立獨立 SQLite 資料庫，絕不觸碰 %LOCALAPPDATA%。
 */
abstract class SQLiteTestSupport {

    @TempDir
    Path tempDir;

    SQLiteConnection sqlite;
    BasicInfoRepo basicInfoRepo;
    TagDefRepo tagDefRepo;
    ImageTagRepo imageTagRepo;
    EmbeddingRepo embeddingRepo;

    @BeforeEach
    void setUpDatabase() {
        sqlite = SQLiteConnection.inDirectory(tempDir.resolve("data"));
        sqlite.initialize();
        basicInfoRepo = new BasicInfoRepo(sqlite);
        tagDefRepo = new TagDefRepo(sqlite);
        imageTagRepo = new ImageTagRepo(sqlite);
        embeddingRepo = new EmbeddingRepo(sqlite);
    }

    static ImageInfo image(String hash, ImageStatus status) {
        return image(hash, "C:\\Library\\" + hash + ".jpg", status);
    }

    static ImageInfo image(String hash, String filePath, ImageStatus status) {
        return new ImageInfo(hash, null, null, filePath, LocalDateTime.of(2024, 5, 1, 12, 30, 15), 1080, 1920, status);
    }

    long countRows(String sql, Object... parameters) {
        return sqlite.withConnection(connection -> queryLong(connection, sql, parameters));
    }

    static long queryLong(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getLong(1);
            }
        }
    }

    void executeRaw(String sql, Object... parameters) throws SQLException {
        try (Connection connection = sqlite.openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }
            statement.executeUpdate();
        }
    }
}
