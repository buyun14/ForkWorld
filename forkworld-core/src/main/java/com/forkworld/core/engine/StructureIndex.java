package com.forkworld.core.engine;

import com.forkworld.core.model.ByteArrayKey;
import com.forkworld.core.scanner.WorldLayoutScanner;
import java.io.IOException;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

/** Only actual starts, never neighboring References. Unknown NBT must not prevent a backup. */
public final class StructureIndex extends NbtCursor {
    public record Start(String id, int x1, int y1, int z1, int x2, int y2, int z2) {}
    public record Page(List<Start> starts, long next) {}
    public record Checked(int chunks, int skipped, int starts) {}
    private record Row(String path, int slot, ByteArrayKey hash, Start start) {}
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final byte[] MARKER = {10,0,6,'s','t','a','r','t','s',10};
    static final int MAX_BYTES = 4 << 20;
    private final List<Start> found = new ArrayList<>();

    private StructureIndex(byte[] raw) throws IOException {
        super(raw);
        require(in.readUnsignedByte() == 10);
        in.readUTF();
        for (int t; (t = in.readUnsignedByte()) != 0;) {
            if (in.readUTF().equals("structures") && t == 10) {
                for (int child; (child = in.readUnsignedByte()) != 0;) {
                    if (in.readUTF().equals("starts") && child == 10) {
                        for (int entry; (entry = in.readUnsignedByte()) != 0;) {
                            require(entry == 10 && found.size() < 128);
                            readStart(in.readUTF());
                        }
                        return;
                    }
                    skip(child, 0);
                }
                return;
            }
            skip(t, 0);
        }
    }

    private void readStart(String key) throws IOException {
        String id = "";
        int[] bounds = null;
        for (int t; (t = in.readUnsignedByte()) != 0;) {
            String field = in.readUTF();
            if (field.equals("id") && t == 8) id = in.readUTF();
            else if (field.equals("Children") && t == 9) {
                int type = in.readUnsignedByte(), n = count();
                require(n <= 8192 && (type == 10 || n == 0));
                for (int i = 0; i < n; i++) {
                    for (int part; (part = in.readUnsignedByte()) != 0;) {
                        if (in.readUTF().equals("BB") && part == 11) {
                            require(count() == 6);
                            int[] b = new int[6];
                            for (int j = 0; j < 6; j++) b[j] = in.readInt();
                            for (int j = 0; j < 3; j++)
                                require(b[j] >= -30000000 && b[j] <= b[j+3] && b[j+3] <= 30000000);
                            if (bounds == null) bounds = b;
                            else for (int j = 0; j < 3; j++) {
                                bounds[j] = Math.min(bounds[j], b[j]);
                                bounds[j+3] = Math.max(bounds[j+3], b[j+3]);
                            }
                        } else skip(part, 0);
                    }
                }
            } else skip(t, 0);
        }
        if (bounds != null && key.equals(id) && id.length() <= 256 && ID.matcher(id).matches())
            found.add(new Start(id, bounds[0], bounds[1], bounds[2], bounds[3], bounds[4], bounds[5]));
    }

    static final class Batch {
        final List<Row> rows = new ArrayList<>();
        int skipped;

        void collect(String path, int slot, ByteArrayKey hash, byte[] raw) {
            if (raw.length > MAX_BYTES) { skipped++; return; }
            // Almost all chunks have empty starts. Do not walk palettes or allocate NBT trees.
            for (int i = 0; i <= raw.length - MARKER.length; i++) {
                if (raw[i] != 10 || !Arrays.equals(raw,i,i+MARKER.length,MARKER,0,MARKER.length)) continue;
                try {
                    for (Start start : new StructureIndex(raw).found) rows.add(new Row(path, slot, hash, start));
                } catch (IOException ignored) { skipped++; }
                break;
            }
        }

        void flush(Connection db) throws SQLException {
            if (rows.isEmpty()) return;
            try (var ps = db.prepareStatement("""
                    INSERT OR IGNORE INTO structure_starts(hash,dim,path,slot,name,x1,y1,z1,x2,y2,z2)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """)) {
                for (Row row : rows) {
                    Start s = row.start;
                    ps.setBytes(1, row.hash.bytes());
                    ps.setString(2, WorldLayoutScanner.extractDimensionLabel(row.path));
                    ps.setString(3, row.path);
                    ps.setInt(4, row.slot);
                    ps.setString(5, s.id);
                    ps.setInt(6, s.x1);
                    ps.setInt(7, s.y1);
                    ps.setInt(8, s.z1);
                    ps.setInt(9, s.x2);
                    ps.setInt(10, s.y2);
                    ps.setInt(11, s.z2);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
    }

    // Keyset pagination also bounds work when old snapshots have many superseded versions.
    // A cold map (or a disabled cache) must not replay a whole world's chunk_deltas.
    // Walk parents for this exact primary key; the first delta, including a tombstone, wins.
    private static final String LOOKUP = """
            WITH RECURSIVE chain(id,parent,checkpoint) AS (
                SELECT id,parent_id,is_checkpoint FROM snapshots WHERE id=? AND status='COMMITTED'
                UNION ALL
                SELECT s.id,s.parent_id,s.is_checkpoint FROM snapshots s JOIN chain c ON s.id=c.parent
                WHERE c.checkpoint=0 AND s.id<c.id AND s.status='COMMITTED'
            )
            SELECT CASE WHEN d.deleted=0 THEN d.blob_hash END FROM chain c
            CROSS JOIN chunk_deltas d ON d.snapshot_id=c.id
            WHERE d.region_path=? AND d.slot_index=? ORDER BY c.id DESC LIMIT 1
            """;

    private static boolean matches(PreparedStatement lookup, long id, String path, int slot, byte[] hash)
            throws SQLException {
        lookup.setLong(1,id);
        lookup.setString(2,path);
        lookup.setInt(3,slot);
        try (var result = lookup.executeQuery()) {
            return result.next() && Arrays.equals(hash,result.getBytes(1));
        }
    }

    static Page page(Connection db, MapSnapshot map, long id, String dim, long cursor) throws SQLException {
        var starts = new ArrayList<Start>();
        int limit = map == null ? 24 : 512;
        long deadline = System.nanoTime() + 150_000_000L;
        try (var lookup = map == null ? db.prepareStatement(LOOKUP) : null;
             var ps = db.prepareStatement("""
                SELECT rowid,hash,path,slot,name,x1,y1,z1,x2,y2,z2 FROM structure_starts
                WHERE dim=? AND rowid>? ORDER BY rowid LIMIT ?
                """)) {
            ps.setString(1, dim);
            ps.setLong(2, cursor);
            ps.setInt(3,limit+1);
            int count = 0;
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (count >= limit || (count > 0 && System.nanoTime() >= deadline)) return new Page(starts,cursor);
                    count++;
                    cursor = rs.getLong(1);
                    String path = rs.getString(3);
                    int slot = rs.getInt(4);
                    byte[] hash = rs.getBytes(2);
                    if (map == null ? matches(lookup,id,path,slot,hash) : map.matches(path,slot,hash))
                        starts.add(new Start(rs.getString(5),rs.getInt(6),rs.getInt(7),rs.getInt(8),
                                rs.getInt(9),rs.getInt(10),rs.getInt(11)));
                }
            }
        }
        return new Page(starts,0);
    }
}
