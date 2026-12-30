package com.forkworld.core.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Manages the SQLite WAL database connection, schema initialization, and startup crash recovery.
 */
public final class RepositoryDatabase implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(RepositoryDatabase.class);
    public static final int SCHEMA_VERSION = 2;

    private final Path dbPath;
    private final Connection connection;

    private RepositoryDatabase(Path dbPath, Connection connection) {
        this.dbPath = dbPath;
        this.connection = connection;
    }

    public static RepositoryDatabase open(Path dbPath) throws IOException {
        Path normalized = dbPath.toAbsolutePath().normalize();
        if (normalized.getParent() != null) {
            Files.createDirectories(normalized.getParent());
        }
        boolean isNewDb = !Files.exists(normalized) || Files.size(normalized) == 0;
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new IOException("SQLite JDBC driver not found on classpath", e);
        }

        String jdbcUrl = "jdbc:sqlite:" + normalized;
        try {
            Connection conn = DriverManager.getConnection(jdbcUrl);
            conn.setAutoCommit(true);
            try (Statement st = conn.createStatement()) {
                if (isNewDb) {
                    st.execute("PRAGMA page_size = 4096");
                    st.execute("PRAGMA auto_vacuum = INCREMENTAL");
                }
                st.execute("PRAGMA journal_mode = WAL");
                st.execute("PRAGMA synchronous = NORMAL");
                st.execute("PRAGMA foreign_keys = ON");
                st.execute("PRAGMA busy_timeout = 30000");
                st.execute("PRAGMA journal_size_limit = 16777216"); // 16 MiB WAL cap
                st.execute("PRAGMA cache_size = -65536"); // ~64 MiB page cache
            }
            RepositoryDatabase db = new RepositoryDatabase(normalized, conn);
            db.initSchema();
            db.recoverIncompleteSnapshots();
            return db;
        } catch (SQLException e) {
            throw new IOException("Failed to open SQLite repository at " + normalized, e);
        }
    }

    private void initSchema() throws SQLException {
        try (Statement st = connection.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS meta (
                        key   TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    ) WITHOUT ROWID
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS blobs (
                        hash        BLOB PRIMARY KEY,
                        raw_size    INTEGER NOT NULL,
                        stored_size INTEGER NOT NULL,
                        codec       INTEGER NOT NULL,
                        data        BLOB NOT NULL
                    ) WITHOUT ROWID
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS structure_starts (
                        hash BLOB NOT NULL REFERENCES blobs(hash) ON DELETE CASCADE,
                        dim TEXT NOT NULL, path TEXT NOT NULL, slot INTEGER NOT NULL,
                        name TEXT NOT NULL, x1 INTEGER, y1 INTEGER, z1 INTEGER,
                        x2 INTEGER, y2 INTEGER, z2 INTEGER,
                        PRIMARY KEY(hash, path, slot, name)
                    )
                    """);
            st.execute("CREATE INDEX IF NOT EXISTS structure_dimension ON structure_starts(dim)");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS snapshots (
                        id              INTEGER PRIMARY KEY AUTOINCREMENT,
                        uuid            TEXT NOT NULL UNIQUE,
                        parent_id       INTEGER REFERENCES snapshots(id),
                        branch          TEXT NOT NULL,
                        created_at      INTEGER NOT NULL,
                        trigger_reason  TEXT NOT NULL,
                        message         TEXT NOT NULL DEFAULT '',
                        status          TEXT NOT NULL,
                        is_checkpoint   INTEGER NOT NULL DEFAULT 0,
                        stats_json      TEXT NOT NULL DEFAULT '{}',
                        env_manifest    TEXT NOT NULL DEFAULT '{}',
                        content_hash    TEXT NOT NULL DEFAULT '',
                        logical_bytes   INTEGER NOT NULL DEFAULT 0,
                        chunk_count     INTEGER NOT NULL DEFAULT 0,
                        player_count    INTEGER NOT NULL DEFAULT 0,
                        hotspot_summary TEXT NOT NULL DEFAULT ''
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS tags (
                        name        TEXT PRIMARY KEY,
                        snapshot_id INTEGER NOT NULL REFERENCES snapshots(id) ON DELETE CASCADE,
                        created_at  INTEGER NOT NULL,
                        note        TEXT NOT NULL DEFAULT ''
                    ) WITHOUT ROWID
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS pending_ops (
                        id           INTEGER PRIMARY KEY AUTOINCREMENT,
                        op_type      TEXT NOT NULL,
                        dimension    TEXT NOT NULL,
                        chunk_x      INTEGER NOT NULL,
                        chunk_z      INTEGER NOT NULL,
                        snapshot_ref TEXT,
                        created_at   INTEGER NOT NULL,
                        status       TEXT NOT NULL DEFAULT 'PENDING'
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS branches (
                        name          TEXT PRIMARY KEY,
                        head_snapshot INTEGER REFERENCES snapshots(id),
                        created_at    INTEGER NOT NULL,
                        description   TEXT NOT NULL DEFAULT ''
                    ) WITHOUT ROWID
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chunk_deltas (
                        snapshot_id INTEGER NOT NULL REFERENCES snapshots(id) ON DELETE CASCADE,
                        region_path TEXT NOT NULL,
                        slot_index  INTEGER NOT NULL,
                        deleted     INTEGER NOT NULL DEFAULT 0,
                        blob_hash   BLOB REFERENCES blobs(hash),
                        orig_codec  INTEGER NOT NULL DEFAULT 2,
                        timestamp   INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY (snapshot_id, region_path, slot_index)
                    ) WITHOUT ROWID
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS file_deltas (
                        snapshot_id  INTEGER NOT NULL REFERENCES snapshots(id) ON DELETE CASCADE,
                        rel_path     TEXT NOT NULL,
                        deleted      INTEGER NOT NULL DEFAULT 0,
                        blob_hash    BLOB REFERENCES blobs(hash),
                        file_size    INTEGER NOT NULL DEFAULT 0,
                        mtime_millis INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY (snapshot_id, rel_path)
                    ) WITHOUT ROWID
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS scan_cache (
                        branch       TEXT NOT NULL,
                        rel_path     TEXT NOT NULL,
                        mtime_millis INTEGER NOT NULL,
                        file_size    INTEGER NOT NULL,
                        mca_header   BLOB,
                        PRIMARY KEY (branch, rel_path)
                    ) WITHOUT ROWID
                    """);
            st.execute("CREATE INDEX IF NOT EXISTS idx_snapshots_branch_status ON snapshots(branch, status)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_snapshots_parent ON snapshots(parent_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_chunk_deltas_blob ON chunk_deltas(blob_hash)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_file_deltas_blob ON file_deltas(blob_hash)");
        }

        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR IGNORE INTO meta(key, value) VALUES ('schema_version', ?)")) {
            ps.setString(1, String.valueOf(SCHEMA_VERSION));
            ps.executeUpdate();
        }
        int currentVer = SCHEMA_VERSION;
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT value FROM meta WHERE key = 'schema_version'");
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                currentVer = Integer.parseInt(rs.getString(1));
                if (currentVer > SCHEMA_VERSION) {
                    throw new SQLException("Unsupported newer ForkWorld schema version: " + currentVer);
                }
            }
        }
        if (currentVer < 2) {
            migrateV1ToV2();
        }
    }

    private void migrateV1ToV2() throws SQLException {
        LOGGER.info("Migrating ForkWorld repository schema from v1 to v2 at {}", dbPath);
        ensureColumn("snapshots", "content_hash", "TEXT NOT NULL DEFAULT ''");
        ensureColumn("snapshots", "logical_bytes", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn("snapshots", "chunk_count", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn("snapshots", "player_count", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn("snapshots", "hotspot_summary", "TEXT NOT NULL DEFAULT ''");
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE meta SET value = ? WHERE key = 'schema_version'")) {
            ps.setString(1, String.valueOf(SCHEMA_VERSION));
            ps.executeUpdate();
        }
    }

    private void ensureColumn(String table, String column, String definition) throws SQLException {
        boolean exists = false;
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    exists = true;
                    break;
                }
            }
        }
        if (!exists) {
            try (Statement st = connection.createStatement()) {
                st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
            }
        }
    }

    /**
     * Cleans up any uncommitted/interrupted snapshots left over from a crash or hard kill.
     * Already-COMMITTED snapshots and branches remain strictly immutable and untouched.
     */
    public int recoverIncompleteSnapshots() throws SQLException {
        int removed;
        try (PreparedStatement ps = connection.prepareStatement(
                "DELETE FROM snapshots WHERE status != 'COMMITTED'")) {
            removed = ps.executeUpdate();
        }
        if (removed > 0) {
            LOGGER.warn("Crash recovery removed {} incomplete (non-COMMITTED) snapshot(s) from {}", removed, dbPath);
        }
        return removed;
    }

    public Path dbPath() {
        return dbPath;
    }

    public Connection connection() {
        return connection;
    }

    public long dbFileBytes() {
        try {
            return Files.exists(dbPath) ? Files.size(dbPath) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    public long walFileBytes() {
        Path wal = Path.of(dbPath.toString() + "-wal");
        try {
            return Files.exists(wal) ? Files.size(wal) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    public void checkpointWal() {
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        } catch (SQLException e) {
            LOGGER.warn("WAL checkpoint failed: {}", e.getMessage());
        }
    }

    @Override
    public void close() throws IOException {
        try {
            checkpointWal();
            connection.close();
        } catch (SQLException e) {
            throw new IOException("Failed to close SQLite repository", e);
        }
    }
}
