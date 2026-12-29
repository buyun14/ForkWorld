package com.forkworld.core.engine;

import com.forkworld.core.model.ByteArrayKey;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.storage.SqliteBlobStore;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

/** Bounded reads on a private SQLite snapshot. Never materializes chunk state. */
public final class SnapshotInspector {
    private static final int MAX_FILE = 8 << 20;
    private static final String[] ROOTS = {"players/data/", "playerdata/"};
    private static final Pattern PLAYER = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.dat");
    private final Path db;

    public SnapshotInspector(Path db) {
        this.db = db;
    }

    public record Player(String uuid, String path, long modified, long size, String hash) {}

    private interface Query<T> {
        T run(Connection c) throws SQLException, IOException;
    }

    private <T> T read(Query<T> query) throws IOException {
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + db.toUri().toASCIIString() + "?mode=ro")) {
            try (var s = c.createStatement()) {
                s.execute("PRAGMA busy_timeout=250");
            }
            c.setAutoCommit(false);
            return query.run(c);
        } catch (SQLException e) {
            throw new IOException("快照读取失败，请稍后重试", e);
        }
    }

    public EnvironmentManifest environment(long id) throws IOException {
        return read(c -> {
            try (var s = c.prepareStatement("SELECT env_manifest FROM snapshots WHERE id=? AND status='COMMITTED'")) {
                s.setLong(1, id);
                try (var r = s.executeQuery()) {
                    if (!r.next()) throw new IllegalArgumentException("快照不存在");
                    return EnvironmentManifest.fromJson(r.getString(1));
                }
            }
        });
    }

    public List<Player> players(long id) throws IOException {
        return read(c -> list(c, id, null));
    }

    private List<Player> list(Connection c, long id, String uuid) throws SQLException {
        var seen = new HashSet<String>();
        var files = new HashMap<String, Player>();
        int remaining = 20000;
        // Half-open prefix ranges use the (snapshot_id, rel_path) primary key. '0' follows '/'.
        try (var parent = c.prepareStatement("""
                SELECT parent_id,is_checkpoint FROM snapshots WHERE id=? AND status='COMMITTED'
                """);
             var rows = c.prepareStatement("""
                SELECT rel_path,deleted,mtime_millis,file_size,hex(blob_hash) FROM file_deltas
                WHERE snapshot_id=? AND rel_path>=? AND rel_path<? LIMIT ?
                """);
             var exact = c.prepareStatement("""
                SELECT rel_path,deleted,mtime_millis,file_size,hex(blob_hash) FROM file_deltas
                WHERE snapshot_id=? AND rel_path=?
                """)) {
            for (int depth = 0; ; depth++) {
                if (depth >= 256) throw new IllegalArgumentException("快照链过长，请选择较近的检查点");
                parent.setLong(1, id);
                long next;
                try (var r = parent.executeQuery()) {
                    if (!r.next()) throw new IllegalArgumentException("快照不存在或链不完整");
                    next = r.getBoolean(2) ? 0 : r.getLong(1);
                }
                for (String root : ROOTS) {
                    String start = uuid == null ? root : root + uuid + ".dat";
                    if (seen.contains(start)) continue;
                    var query = uuid == null ? rows : exact;
                    query.setLong(1, id);
                    query.setString(2, start);
                    if (uuid == null) {
                        query.setString(3, root.substring(0, root.length()-1) + "0");
                        query.setInt(4, remaining + 1);
                    }
                    try (var r = query.executeQuery()) {
                        while (r.next()) {
                            if (--remaining < 0) throw new IllegalArgumentException("玩家索引超过单次读取上限");
                            String path = r.getString(1);
                            String name = path.substring(root.length());
                            if (!PLAYER.matcher(name).matches() || !seen.add(path) || r.getBoolean(2)) continue;
                            String key = name.substring(0, 36);
                            var player = new Player(key, path, r.getLong(3), r.getLong(4), r.getString(5));
                            if (root.equals(ROOTS[0])) files.put(key, player);
                            else files.putIfAbsent(key, player);
                        }
                    }
                    if (uuid != null && files.containsKey(uuid) && files.get(uuid).path.startsWith(ROOTS[0]))
                        return List.of(files.get(uuid));
                }
                if (next == 0 || (uuid != null && seen.size() == ROOTS.length)) break;
                id = next;
            }
        }
        return files.values().stream().sorted(Comparator.comparingLong(Player::modified).reversed()
                .thenComparing(Player::uuid)).toList();
    }

    public byte[] playerData(long id, String uuid) throws IOException {
        return playerUnlessUnchanged(id, uuid, null).data();
    }

    public record PlayerFile(String hash, byte[] data) {}

    /** Adjacent snapshots often share a file. Skip the blob entirely for repeated trail points. */
    public PlayerFile playerUnlessUnchanged(long id, String uuid, String previous) throws IOException {
        if (!PLAYER.matcher(uuid + ".dat").matches()) throw new IllegalArgumentException("无效的玩家 UUID");
        var blob = read(c -> {
            var found = list(c, id, uuid);
            if (found.isEmpty()) throw new IllegalArgumentException("此快照中没有该玩家");
            if (found.getFirst().hash.equalsIgnoreCase(previous)) return null;
            return fileBlob(c, HexFormat.of().parseHex(found.getFirst().hash));
        });
        return blob == null ? new PlayerFile(previous, null) : new PlayerFile(blob.hash().toHex(), blob.decode());
    }

    /** Resolve shared storage independently of the player hash. Never fall back to live world files. */
    public byte[] backpackStorage(long snapshot) throws IOException {
        FileBlob blob = read(c -> {
            try (var query = c.prepareStatement("""
                    SELECT s.parent_id,s.is_checkpoint,f.deleted,f.blob_hash
                    FROM snapshots s LEFT JOIN file_deltas f ON f.snapshot_id=s.id AND f.rel_path=?
                    WHERE s.id=? AND s.status='COMMITTED'
                    """)) {
                query.setString(1, "dimensions/minecraft/overworld/data/sophisticatedbackpacks/backpack_storage.dat");
                long id = snapshot;
                for (int depth = 0; depth < 256; depth++) {
                    query.setLong(2, id);
                    try (var row = query.executeQuery()) {
                        if (!row.next()) throw new IOException("背包快照链不完整");
                        if (row.getBoolean(3)) return null;
                        byte[] hash = row.getBytes(4);
                        if (hash != null) return fileBlob(c, hash);
                        id = row.getLong(1);
                        if (row.getBoolean(2) || id == 0) return null;
                    }
                }
                throw new IOException("背包快照链过长");
            }
        });
        return blob == null ? null : blob.decode();
    }

    private record FileBlob(ByteArrayKey hash, int rawSize, int codec, byte[] payload) {
        byte[] decode() throws IOException {
            return SqliteBlobStore.decodeAndVerify(hash, rawSize, codec, payload);
        }
    }

    private static FileBlob fileBlob(Connection c, byte[] hash) throws SQLException, IOException {
        try (var s = c.prepareStatement("""
                SELECT raw_size,codec,data FROM blobs WHERE hash=? AND raw_size BETWEEN 1 AND ?
                AND length(data)<=?
                """)) {
            s.setBytes(1, hash);
            s.setInt(2, MAX_FILE);
            s.setInt(3, MAX_FILE);
            try (var r = s.executeQuery()) {
                if (!r.next()) throw new IOException("玩家文件缺失或超过 8 MiB");
                return new FileBlob(new ByteArrayKey(hash), r.getInt(1), r.getInt(2), r.getBytes(3));
            }
        }
    }
}
