package com.forkworld.core.render;

import com.github.luben.zstd.Zstd;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.*;
import java.util.zip.CRC32;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Disposable, bounded derived data. Never attach this database to a repository transaction. */
public final class TerrainDisk implements AutoCloseable {
    private static final int QUEUE_BYTES = 8 << 20;
    private static final int BATCH_SIZE = 512;
    private final Map<String, byte[]> pending = new LinkedHashMap<>();
    private final Object readLock = new Object();
    private final AtomicLong hits = new AtomicLong(), writes = new AtomicLong(), drops = new AtomicLong();
    private Connection reader, writer;
    private PreparedStatement read;
    private volatile boolean enabled;
    private Thread worker;
    private long limit;
    private int queuedBytes;

    public TerrainDisk(Path path, int mib) {
        if (mib <= 0) return;
        String url = "jdbc:sqlite:" + path.toUri().toASCIIString();
        try {
            writer = DriverManager.getConnection(url);
            try (Statement s = writer.createStatement()) {
                s.execute("PRAGMA busy_timeout=1500");
                try (var rs = s.executeQuery("PRAGMA journal_mode=WAL")) {
                    if (!rs.next() || !"wal".equalsIgnoreCase(rs.getString(1)))
                        throw new SQLException("Terrain database does not support WAL");
                }
                s.execute("PRAGMA synchronous=NORMAL");
                s.execute("CREATE TABLE IF NOT EXISTS terrain_v1(id INTEGER PRIMARY KEY, k TEXT UNIQUE, data BLOB, crc INTEGER)");
                limit = ((long) mib << 20) / number(s, "PRAGMA page_size");
                s.execute("PRAGMA max_page_count=" + limit);
            }
            reader = DriverManager.getConnection(url + "?mode=ro");
            read = reader.prepareStatement("SELECT data,crc FROM terrain_v1 WHERE k=?");
            enabled = true;
            worker = Thread.ofPlatform().name("ForkWorld-terrain-writer").daemon().start(this::writeLoop);
        } catch (SQLException e) {
            disable(e);
            closeConnection(writer);
            closeConnection(reader);
        }
    }

    private static long number(Statement s, String sql) throws SQLException {
        try (var rs = s.executeQuery(sql)) { return rs.getLong(1); }
    }

    private void trim(Statement s) throws SQLException {
        // Reuse free pages. Never VACUUM a large cache during interactive rendering.
        if (number(s, "PRAGMA page_count") - number(s, "PRAGMA freelist_count") > limit * 0.85) {
            s.executeUpdate("DELETE FROM terrain_v1 WHERE id IN (SELECT id FROM terrain_v1 ORDER BY id LIMIT "
                    + "(SELECT max(32,count(*)/8) FROM terrain_v1))");
        }
    }

    public byte[] get(String key, int size) {
        if (!enabled) return null;
        synchronized (pending) {
            byte[] queued = pending.get(key);
            if (queued != null && queued.length == size) {
                hits.incrementAndGet();
                return queued.clone();
            }
        }
        try {
            byte[] compressed;
            long expected;
            synchronized (readLock) {
                if (!enabled) return null;
                read.setString(1, key);
                try (var rows = read.executeQuery()) {
                    if (!rows.next()) return null;
                    compressed = rows.getBytes(1);
                    expected = rows.getLong(2);
                }
            }
            byte[] bytes = Zstd.decompress(compressed, size);
            if (bytes.length != size || crc(bytes) != expected) return null;
            hits.incrementAndGet();
            return bytes;
        } catch (SQLException e) {
            disable(e);
        } catch (com.github.luben.zstd.ZstdException corrupt) {
            // The next successful render replaces this entry.
        }
        return null;
    }

    private static long crc(byte[] data) {
        var crc = new CRC32();
        crc.update(data);
        return crc.getValue();
    }

    public void put(String key, byte[] raw) {
        synchronized (pending) {
            if (!enabled || pending.containsKey(key)) return;
            // Under storage pressure skip a disposable write, never stall an interactive request.
            if (queuedBytes + raw.length > QUEUE_BYTES || pending.size() >= 4096) {
                drops.incrementAndGet();
                return;
            }
            pending.put(key, raw.clone());
            queuedBytes += raw.length;
            if (pending.size() == 1 || pending.size() == BATCH_SIZE) pending.notifyAll();
        }
    }

    private void writeLoop() {
        try (var write = writer.prepareStatement("INSERT OR REPLACE INTO terrain_v1(k,data,crc) VALUES(?,?,?)");
             Statement s = writer.createStatement()) {
            writer.setAutoCommit(false);
            while (true) {
                Map<String, byte[]> batch = new LinkedHashMap<>();
                synchronized (pending) {
                    while (enabled && pending.isEmpty()) pending.wait();
                    if (!enabled && pending.isEmpty()) break;
                    if (enabled && pending.size() < BATCH_SIZE) pending.wait(150);
                    for (var entry : pending.entrySet()) {
                        batch.put(entry.getKey(), entry.getValue());
                        if (batch.size() == BATCH_SIZE) break;
                    }
                }
                // Keep in-flight entries visible to reads until commit. No queue lock during I/O.
                for (var entry : batch.entrySet()) {
                    write.setString(1, entry.getKey());
                    write.setBytes(2, Zstd.compress(entry.getValue(), 1));
                    write.setLong(3, crc(entry.getValue()));
                    write.addBatch();
                }
                trim(s);
                write.executeBatch();
                writer.commit();
                writes.addAndGet(batch.size());
                synchronized (pending) {
                    for (String key : batch.keySet()) queuedBytes -= pending.remove(key).length;
                }
            }
        } catch (SQLException | RuntimeException e) {
            disable(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            disable(e);
        } finally {
            closeConnection(writer);
            synchronized (pending) {
                drops.addAndGet(pending.size());
                pending.clear();
                queuedBytes = 0;
            }
        }
    }

    public long hits() { return hits.get(); }
    public long writes() { return writes.get(); }
    public long drops() { return drops.get(); }
    public int queued() { synchronized (pending) { return pending.size(); } }
    public boolean enabled() { return enabled; }

    private void disable(Exception e) {
        LoggerFactory.getLogger(TerrainDisk.class).warn("Terrain disk cache unavailable: {}", e.getMessage());
        stopAccepting();
    }

    private void stopAccepting() {
        synchronized (pending) {
            enabled = false;
            pending.notifyAll();
        }
    }

    private static void closeConnection(Connection connection) {
        if (connection != null) try { connection.close(); } catch (SQLException ignored) {}
    }

    @Override public void close() {
        stopAccepting();
        synchronized (readLock) { closeConnection(reader); }
        if (worker != null) {
            try {
                worker.join(5000);
                if (worker.isAlive()) worker.interrupt();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
