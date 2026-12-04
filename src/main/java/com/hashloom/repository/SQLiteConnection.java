package com.hashloom.repository;

import com.hashloom.util.RuntimePaths;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;

/**
 * SQLite 連線與綱要初始化（對齊 architecture.md 2.0～2.4）。
 *
 * <ul>
 *   <li>資料庫檔案預設建立於 %LOCALAPPDATA%\Hashloom\hashloom.db；測試可透過建構子注入自訂路徑。</li>
 *   <li>採「每次操作開啟一條短連線」策略；每次建立連線皆依序執行
 *       {@code journal_mode = WAL}、{@code foreign_keys = ON}、{@code busy_timeout = 5000}、{@code synchronous = NORMAL}。</li>
 *   <li>{@link #inTransaction} 以明確 {@code BEGIN IMMEDIATE} 開啟交易，避免背景批次寫入與前台手動編輯併發時之讀轉寫鎖升級失敗。</li>
 *   <li>首次取得連線時執行建表 DDL（BasicInfo、ImageEmbedding、TagDef、ImageTag 與索引），全部 {@code IF NOT EXISTS} 可重入。</li>
 * </ul>
 * [v2 修正] 本類別只負責連線與 DDL，不反向依賴 TagDefRepo；預設標籤種子留待 TagUpdate.initDefaultTags() 寫入。
 */
public class SQLiteConnection {

    public static final String DATABASE_FILE_NAME = RuntimePaths.DATABASE_FILE_NAME;
    public static final int BUSY_TIMEOUT_MILLIS = 5000;

    /** 每次建立連線時依序執行之 PRAGMA（architecture.md 2.0）。 */
    public static final List<String> CONNECTION_PRAGMAS = List.of(
            "PRAGMA journal_mode = WAL",
            "PRAGMA foreign_keys = ON",
            "PRAGMA busy_timeout = " + BUSY_TIMEOUT_MILLIS,
            "PRAGMA synchronous = NORMAL");

    /** 建表 DDL（architecture.md 2.1～2.4），依外鍵相依順序排列。 */
    static final List<String> SCHEMA_DDL = List.of(
            // 2.1 BasicInfo：FilePath 唯一性由具名唯一索引 idx_basicinfo_filepath 提供（等效 UNIQUE 約束，避免重複建立自動索引）
            """
            CREATE TABLE IF NOT EXISTS BasicInfo (
                ImageHash  TEXT    PRIMARY KEY NOT NULL CHECK (length(ImageHash) > 0),
                dHash      TEXT    NULL,
                pHash      TEXT    NULL,
                FilePath   TEXT    NOT NULL CHECK (length(FilePath) > 0),
                DateCreate INTEGER NOT NULL,
                Length     INTEGER NOT NULL CHECK (Length >= 0),
                Width      INTEGER NOT NULL CHECK (Width >= 0),
                Status     TEXT    NOT NULL DEFAULT 'not yet'
                                   CHECK (Status IN ('not yet', 'done', 'need update'))
            )""",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_basicinfo_filepath ON BasicInfo (FilePath)",
            "CREATE INDEX IF NOT EXISTS idx_basicinfo_status ON BasicInfo (Status)",
            "CREATE INDEX IF NOT EXISTS idx_basicinfo_datecreate ON BasicInfo (DateCreate)",
            // 2.2 ImageEmbedding
            """
            CREATE TABLE IF NOT EXISTS ImageEmbedding (
                ImageHash TEXT PRIMARY KEY NOT NULL
                               REFERENCES BasicInfo (ImageHash) ON DELETE CASCADE,
                Vector    BLOB NOT NULL CHECK (length(Vector) > 0)
            )""",
            // 2.3 TagDef：TagName 去首尾空白、非空、大小寫不敏感唯一
            """
            CREATE TABLE IF NOT EXISTS TagDef (
                TagId      INTEGER PRIMARY KEY AUTOINCREMENT,
                TagName    TEXT    NOT NULL COLLATE NOCASE UNIQUE
                                   CHECK (length(TagName) > 0 AND TagName = trim(TagName)),
                TextVector BLOB    NULL,
                IsDefault  INTEGER NOT NULL DEFAULT 0 CHECK (IsDefault IN (0, 1))
            )""",
            // 2.4 ImageTag：複合主鍵 (ImageHash, TagId)，雙外鍵級聯刪除
            """
            CREATE TABLE IF NOT EXISTS ImageTag (
                ImageHash TEXT    NOT NULL REFERENCES BasicInfo (ImageHash) ON DELETE CASCADE,
                TagId     INTEGER NOT NULL REFERENCES TagDef (TagId) ON DELETE CASCADE,
                IsMatch   INTEGER NOT NULL CHECK (IsMatch IN (0, 1)),
                IsManual  INTEGER NOT NULL DEFAULT 0 CHECK (IsManual IN (0, 1)),
                PRIMARY KEY (ImageHash, TagId)
            )""",
            // 依標籤篩選（Search: TagId + IsMatch = 1）與 TagDef 級聯刪除時查找子列
            "CREATE INDEX IF NOT EXISTS idx_imagetag_tagid_ismatch ON ImageTag (TagId, IsMatch)");

    private static final System.Logger LOGGER = System.getLogger(SQLiteConnection.class.getName());

    private final Path databaseFile;
    private final String jdbcUrl;
    private final Object schemaLock = new Object();
    private volatile boolean schemaReady;

    /**
     * 使用預設位置 %LOCALAPPDATA%\Hashloom\hashloom.db。
     */
    public SQLiteConnection() {
        this(RuntimePaths.resolveDatabaseFile());
    }

    /**
     * 注入自訂資料庫檔案完整路徑（供測試使用）。建構子不進行任何磁碟 I/O。
     */
    public SQLiteConnection(Path databaseFile) {
        this.databaseFile = Objects.requireNonNull(databaseFile, "databaseFile must not be null")
                .toAbsolutePath().normalize();
        this.jdbcUrl = "jdbc:sqlite:" + this.databaseFile;
    }

    /**
     * 於指定資料目錄下使用 hashloom.db。
     */
    public static SQLiteConnection inDirectory(Path dataDirectory) {
        Objects.requireNonNull(dataDirectory, "dataDirectory must not be null");
        return new SQLiteConnection(dataDirectory.resolve(DATABASE_FILE_NAME));
    }

    public Path getDatabaseFile() {
        return databaseFile;
    }

    /**
     * 立即建立資料庫檔案並確保四張資料表與索引存在（供啟動流程呼叫；重複呼叫無副作用）。
     */
    public void initialize() {
        withConnection(connection -> null);
    }

    /**
     * 開啟一條已套用 PRAGMA 並確保綱要存在之新連線；呼叫端負責關閉（建議 try-with-resources）。
     */
    public Connection openConnection() throws SQLException {
        Connection connection = openConfiguredConnection();
        if (!schemaReady) {
            try {
                ensureSchema(connection);
            } catch (SQLException | RuntimeException ex) {
                closeQuietly(connection, ex);
                throw ex;
            }
        }
        return connection;
    }

    /**
     * 以自動提交模式執行一段資料庫工作。
     */
    public <T> T withConnection(SqlWork<T> work) {
        Objects.requireNonNull(work, "work must not be null");
        try (Connection connection = openConnection()) {
            return work.execute(connection);
        } catch (SQLException ex) {
            throw new RepositoryException("SQLite operation failed: " + ex.getMessage(), ex);
        }
    }

    /**
     * 以單一交易（BEGIN IMMEDIATE）執行一段資料庫工作；任何例外皆回滾。
     */
    public <T> T inTransaction(SqlWork<T> work) {
        Objects.requireNonNull(work, "work must not be null");
        try (Connection connection = openConnection()) {
            return executeInTransaction(connection, work);
        } catch (SQLException ex) {
            throw new RepositoryException("SQLite transaction failed: " + ex.getMessage(), ex);
        }
    }

    /**
     * 於既有連線上以明確 BEGIN IMMEDIATE / COMMIT 包覆工作（連線維持 JDBC autocommit 模式，
     * 避免驅動於 commit() 後自動重開交易而再次佔用寫鎖）。
     */
    private static <T> T executeInTransaction(Connection connection, SqlWork<T> work) throws SQLException {
        try (Statement control = connection.createStatement()) {
            control.execute("BEGIN IMMEDIATE");
            try {
                T result = work.execute(connection);
                control.execute("COMMIT");
                return result;
            } catch (SQLException | RuntimeException ex) {
                try {
                    control.execute("ROLLBACK");
                } catch (SQLException rollbackEx) {
                    ex.addSuppressed(rollbackEx);
                }
                throw ex;
            }
        }
    }

    private Connection openConfiguredConnection() throws SQLException {
        Path directory = databaseFile.getParent();
        if (directory != null) {
            try {
                RuntimePaths.ensureDirectoryExists(directory);
            } catch (IOException ex) {
                throw new SQLException("Failed to create database directory: " + directory, ex);
            }
        }
        SQLiteConfig config = new SQLiteConfig();
        // 開啟階段即套用忙碌等待，涵蓋首次切換 WAL 時之鎖競爭（隨後仍以 PRAGMA 明確設定）
        config.setBusyTimeout(BUSY_TIMEOUT_MILLIS);
        Connection connection = DriverManager.getConnection(jdbcUrl, config.toProperties());
        try {
            applyConnectionPragmas(connection);
        } catch (SQLException | RuntimeException ex) {
            closeQuietly(connection, ex);
            throw ex;
        }
        return connection;
    }

    private void applyConnectionPragmas(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (String pragma : CONNECTION_PRAGMAS) {
                boolean hasResult = statement.execute(pragma);
                if (hasResult && pragma.startsWith("PRAGMA journal_mode")) {
                    try (ResultSet resultSet = statement.getResultSet()) {
                        String mode = resultSet.next() ? resultSet.getString(1) : null;
                        if (!"wal".equalsIgnoreCase(mode)) {
                            LOGGER.log(System.Logger.Level.WARNING,
                                    "SQLite journal_mode is ''{0}'' instead of WAL for {1}", mode, databaseFile);
                        }
                    }
                }
            }
        }
    }

    private void ensureSchema(Connection connection) throws SQLException {
        synchronized (schemaLock) {
            if (schemaReady) {
                return;
            }
            executeInTransaction(connection, conn -> {
                try (Statement statement = conn.createStatement()) {
                    for (String ddl : SCHEMA_DDL) {
                        statement.execute(ddl);
                    }
                }
                return null;
            });
            schemaReady = true;
        }
    }

    private static void closeQuietly(Connection connection, Exception original) {
        try {
            connection.close();
        } catch (SQLException closeEx) {
            original.addSuppressed(closeEx);
        }
    }

    /**
     * 可拋出 SQLException 之資料庫工作單元。
     */
    @FunctionalInterface
    public interface SqlWork<T> {
        T execute(Connection connection) throws SQLException;
    }
}
