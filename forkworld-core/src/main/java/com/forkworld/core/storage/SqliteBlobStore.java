package com.forkworld.core.storage;

import com.forkworld.core.model.ByteArrayKey;
import com.forkworld.core.model.GcStats;
import com.forkworld.core.model.VerifyReport;
import com.github.luben.zstd.Zstd;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * SQLite WAL inline-blob Content-Addressable Storage implementation using SHA-256 + Zstd.
 */
public final class SqliteBlobStore implements BlobStore {
    public static final int CODEC_RAW = 0;
    public static final int CODEC_ZSTD = 1;

    private static final ThreadLocal<MessageDigest> SHA256 = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    });

    private final RepositoryDatabase db;

    public SqliteBlobStore(RepositoryDatabase db) {
        this.db = db;
    }

    public static ByteArrayKey sha256(byte[] raw) {
        MessageDigest md = SHA256.get();
        md.reset();
        return new ByteArrayKey(md.digest(raw));
    }

    public record EncodedBlob(ByteArrayKey hash, int rawSize, int storedSize, int codec, byte[] payload) {
    }

    /**
     * Hashes and compresses raw bytes purely in memory (safe to run outside SQLite transaction/lock).
     */
    public static EncodedBlob encode(byte[] rawBytes, int zstdLevel) {
        ByteArrayKey hash = sha256(rawBytes);
        byte[] compressed = Zstd.compress(rawBytes, zstdLevel);
        if (compressed.length < rawBytes.length) {
            return new EncodedBlob(hash, rawBytes.length, compressed.length, CODEC_ZSTD, compressed);
        } else {
            return new EncodedBlob(hash, rawBytes.length, rawBytes.length, CODEC_RAW, rawBytes);
        }
    }

    public static byte[] decodeAndVerify(ByteArrayKey expectedHash, int rawSize, int codec, byte[] payload) throws IOException {
        byte[] raw = switch (codec) {
            case CODEC_RAW -> payload;
            case CODEC_ZSTD -> Zstd.decompress(payload, rawSize);
            default -> throw new IOException("Unknown blob codec " + codec + " for " + expectedHash.toHex());
        };
        if (raw.length != rawSize) {
            throw new IOException("Blob size mismatch for " + expectedHash.toHex()
                    + ": expected " + rawSize + ", got " + raw.length);
        }
        ByteArrayKey actual = sha256(raw);
        if (!actual.equals(expectedHash)) {
            throw new IOException("SHA-256 mismatch for blob " + expectedHash.toHex()
                    + ": computed " + actual.toHex());
        }
        return raw;
    }

    @Override
    public PutResult putIfAbsent(byte[] rawBytes, int zstdLevel) throws IOException {
        ByteArrayKey hash = sha256(rawBytes);
        if (exists(hash)) {
            return new PutResult(hash, false, rawBytes.length, 0);
        }
        EncodedBlob enc = encode(rawBytes, zstdLevel);
        boolean inserted = insertEncoded(enc);
        return new PutResult(enc.hash(), inserted, enc.rawSize(), inserted ? enc.storedSize() : 0);
    }

    public boolean insertEncoded(EncodedBlob enc) throws IOException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT OR IGNORE INTO blobs(hash, raw_size, stored_size, codec, data) VALUES (?, ?, ?, ?, ?)")) {
            ps.setBytes(1, enc.hash().bytes());
            ps.setInt(2, enc.rawSize());
            ps.setInt(3, enc.storedSize());
            ps.setInt(4, enc.codec());
            ps.setBytes(5, enc.payload());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IOException("Failed to store blob " + enc.hash(), e);
        }
    }

    @Override
    public boolean exists(ByteArrayKey hash) throws IOException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "SELECT 1 FROM blobs WHERE hash = ?")) {
            ps.setBytes(1, hash.bytes());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IOException("Failed to check existence of blob " + hash, e);
        }
    }

    @Override
    public byte[] get(ByteArrayKey hash) throws IOException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "SELECT raw_size, codec, data FROM blobs WHERE hash = ?")) {
            ps.setBytes(1, hash.bytes());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IOException("Missing blob in repository: " + hash.toHex());
                }
                int rawSize = rs.getInt(1);
                int codec = rs.getInt(2);
                byte[] payload = rs.getBytes(3);
                return decodeAndVerify(hash, rawSize, codec, payload);
            }
        } catch (SQLException e) {
            throw new IOException("Failed to read blob " + hash, e);
        }
    }

    @Override
    public VerifyReport verifyAll() throws IOException {
        long start = System.currentTimeMillis();
        long checked = 0;
        long valid = 0;
        long corrupt = 0;
        long rawBytesChecked = 0;
        List<String> errors = new ArrayList<>();

        try (Statement st = db.connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT hash, raw_size, codec, data FROM blobs")) {
            while (rs.next()) {
                checked++;
                ByteArrayKey hash = new ByteArrayKey(rs.getBytes(1));
                int rawSize = rs.getInt(2);
                int codec = rs.getInt(3);
                byte[] data = rs.getBytes(4);
                try {
                    byte[] raw = decodeAndVerify(hash, rawSize, codec, data);
                    rawBytesChecked += raw.length;
                    valid++;
                } catch (Exception e) {
                    corrupt++;
                    if (errors.size() < 50) {
                        errors.add(hash.toHex() + ": " + e.getMessage());
                    }
                }
            }
        } catch (SQLException e) {
            throw new IOException("Failed during blob verification scan", e);
        }
        return new VerifyReport(checked, valid, corrupt, 0, rawBytesChecked, System.currentTimeMillis() - start, errors);
    }

    @Override
    public VerifyReport verifyHashes(Collection<ByteArrayKey> hashes) throws IOException {
        long start = System.currentTimeMillis();
        long checked = 0;
        long valid = 0;
        long corrupt = 0;
        long missing = 0;
        long rawBytesChecked = 0;
        List<String> errors = new ArrayList<>();

        try (PreparedStatement ps = db.connection().prepareStatement(
                "SELECT raw_size, codec, data FROM blobs WHERE hash = ?")) {
            for (ByteArrayKey hash : hashes) {
                checked++;
                ps.setBytes(1, hash.bytes());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        missing++;
                        if (errors.size() < 50) {
                            errors.add(hash.toHex() + ": missing from blobs table");
                        }
                        continue;
                    }
                    int rawSize = rs.getInt(1);
                    int codec = rs.getInt(2);
                    byte[] data = rs.getBytes(3);
                    try {
                        byte[] raw = decodeAndVerify(hash, rawSize, codec, data);
                        rawBytesChecked += raw.length;
                        valid++;
                    } catch (Exception e) {
                        corrupt++;
                        if (errors.size() < 50) {
                            errors.add(hash.toHex() + ": " + e.getMessage());
                        }
                    }
                }
            }
        } catch (SQLException e) {
            throw new IOException("Failed during targeted blob verification", e);
        }
        return new VerifyReport(checked, valid, corrupt, missing, rawBytesChecked, System.currentTimeMillis() - start, errors);
    }

    public enum Compaction { REUSE, INCREMENTAL, FULL }

    @Override
    public GcStats deleteUnreferenced(Set<ByteArrayKey> reachableHashes, boolean vacuum) throws IOException {
        return deleteUnreferenced(reachableHashes, vacuum ? Compaction.FULL : Compaction.INCREMENTAL);
    }

    public GcStats deleteUnreferenced(Set<ByteArrayKey> reachableHashes, Compaction compaction) throws IOException {
        long start = System.currentTimeMillis();
        long dbBefore = db.dbFileBytes();
        long totalBefore = 0;
        long deleted = 0;
        long reclaimedStored = 0;
        long reclaimedRaw = 0;

        Connection conn = db.connection();
        boolean prevAutoCommit = true;
        try {
            prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);

            List<byte[]> toDelete = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT hash, raw_size, stored_size FROM blobs")) {
                while (rs.next()) {
                    totalBefore++;
                    byte[] rawHash = rs.getBytes(1);
                    ByteArrayKey key = new ByteArrayKey(rawHash);
                    if (!reachableHashes.contains(key)) {
                        toDelete.add(rawHash);
                        reclaimedRaw += rs.getLong(2);
                        reclaimedStored += rs.getLong(3);
                    }
                }
            }

            try (PreparedStatement del = conn.prepareStatement("DELETE FROM blobs WHERE hash = ?")) {
                for (byte[] h : toDelete) {
                    del.setBytes(1, h);
                    del.addBatch();
                    deleted++;
                }
                if (deleted > 0) {
                    del.executeBatch();
                }
            }
            conn.commit();
            conn.setAutoCommit(prevAutoCommit);

            if (deleted > 0) {
                try (Statement st = conn.createStatement()) {
                    switch (compaction) {
                        case FULL -> st.execute("VACUUM");
                        case INCREMENTAL -> st.execute("PRAGMA incremental_vacuum");
                        case REUSE -> { /* Keep freed pages for subsequent snapshots. */ }
                    }
                    st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
                }
            }
        } catch (SQLException e) {
            try {
                conn.rollback();
                conn.setAutoCommit(prevAutoCommit);
            } catch (SQLException ignored) {
            }
            throw new IOException("GC failed", e);
        }

        long dbAfter = db.dbFileBytes();
        return new GcStats(totalBefore, deleted, reclaimedStored, reclaimedRaw, dbBefore, dbAfter,
                System.currentTimeMillis() - start);
    }
}
