package com.forkworld.core.engine;

import com.forkworld.core.anvil.AnvilRegionReader;
import com.forkworld.core.model.ChunkDiffEntry;
import com.forkworld.core.model.ChunkSummary;
import com.forkworld.core.model.DimensionInfo;
import com.forkworld.core.scanner.WorldLayoutScanner;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/** Read-only map projection. Never used to reconstruct files, restore chunks or verify backups. */
final class MapSnapshot {
    private static final int HASH = 32;

    /** Allocate 128-slot pages on demand so a scattered world does not pay for every empty slot. */
    private static final class Region {
        final BitSet present;
        final byte[][] hashes;
        final int[][] stamps;
        final String dimension;
        final boolean terrain;
        int owners; // Accessed only under the repository monitor.

        Region(String path) {
            dimension = WorldLayoutScanner.extractDimensionLabel(path);
            terrain = "region".equals(WorldLayoutScanner.extractRegionType(path));
            present = new BitSet(1024);
            hashes = new byte[8][];
            stamps = new int[8][];
        }

        Region(Region source) {
            dimension = source.dimension;
            terrain = source.terrain;
            present = (BitSet) source.present.clone();
            hashes = new byte[8][];
            stamps = new int[8][];
            for (int i = 0; i < 8; i++) if (source.hashes[i] != null) {
                hashes[i] = source.hashes[i].clone();
                stamps[i] = source.stamps[i].clone();
            }
        }

        void put(int slot, byte[] hash, int stamp) throws IOException {
            if (slot < 0 || slot >= 1024) throw new IOException("Invalid region slot " + slot);
            present.set(slot, hash != null);
            if (hash == null || !terrain) return;
            if (hash.length != HASH) throw new IOException("Invalid terrain hash length");
            int page = slot >>> 7;
            if (hashes[page] == null) {
                hashes[page] = new byte[128 * HASH];
                stamps[page] = new int[128];
            }
            System.arraycopy(hash, 0, hashes[page], offset(slot), HASH);
            stamps[page][slot & 127] = stamp;
        }

        int size(BlobSizeIndex sizes, int slot) { return sizes.getOrDefault(hashes[slot >>> 7], offset(slot), 0); }
        int stamp(int slot) { return stamps[slot >>> 7][slot & 127]; }
        static int offset(int slot) { return (slot & 127) * HASH; }
        String prefix(int slot) {
            int from = offset(slot);
            return HexFormat.of().formatHex(hashes[slot >>> 7], from, from + 6);
        }
        boolean same(Region other, int slot) {
            int from = offset(slot);
            return this == other || Arrays.equals(hashes[slot >>> 7], from, from + HASH,
                    other.hashes[slot >>> 7], from, from + HASH);
        }
    }

    private final Map<String, Region> regions;
    private List<DimensionInfo> dimensions;

    MapSnapshot(MapSnapshot parent) {
        regions = parent == null ? new HashMap<>() : new HashMap<>(parent.regions);
    }

    // Apply only to an unpublished view. Rows for each path are contiguous in the primary key.
    void apply(Connection db, long id, MapSnapshot shared) throws SQLException, IOException {
        try (var query = db.prepareStatement("""
                SELECT region_path, slot_index, CASE WHEN deleted=0 THEN blob_hash END, timestamp
                FROM chunk_deltas WHERE snapshot_id=? ORDER BY region_path,slot_index
                """)) {
            query.setLong(1, id);
            try (var rows = query.executeQuery()) {
                String last = null;
                Region region = null;
                while (rows.next()) {
                    String path = rows.getString(1);
                    if (!path.equals(last)) {
                        last = path;
                        region = regions.get(path);
                        if (region == null) regions.put(path, region = new Region(path));
                        else if (shared != null && shared.regions.get(path) == region)
                            regions.put(path, region = new Region(region));
                    }
                    region.put(rows.getInt(2), rows.getBytes(3), rows.getInt(4));
                }
            }
        }
        regions.values().removeIf(r -> r.present.isEmpty());
    }

    long bytes() { return account(0); }
    long retain() { return account(1); }
    long release() { return account(-1); }

    // Charge shared regions on their first insertion and release on the last eviction.
    private long account(int change) {
        long total = 512 + regions.size() * 256L;
        for (Region r : regions.values()) {
            if (change > 0 && r.owners++ > 0) continue;
            if (change < 0 && --r.owners > 0) continue;
            total += 1024;
            for (byte[] page : r.hashes) if (page != null) total += page.length + 576;
        }
        return total;
    }

    boolean matches(String path, int slot, byte[] hash) {
        Region r = regions.get(path);
        if (r == null || !r.terrain || !r.present.get(slot)) return false;
        int from = Region.offset(slot);
        return Arrays.equals(r.hashes[slot >>> 7], from, from + HASH, hash, 0, HASH);
    }

    void countAll(Map<String, Long> counts) {
        for (var r : regions.values()) counts.merge(r.dimension, (long) r.present.cardinality(), Long::sum);
    }

    List<DimensionInfo> cachedDimensions() {
        return dimensions == null ? null : new ArrayList<>(dimensions);
    }

    List<DimensionInfo> dimensions(BlobSizeIndex sizes) throws IOException {
        Map<String, long[]> totals = new TreeMap<>();
        for (var entry : regions.entrySet()) {
            Region region = entry.getValue();
            if (!region.terrain) continue;
            var rc = AnvilRegionReader.parseRegionCoords(Path.of(entry.getKey()));
            var a = totals.computeIfAbsent(region.dimension, k -> new long[]{0,0,Long.MAX_VALUE,Long.MIN_VALUE,Long.MAX_VALUE,Long.MIN_VALUE});
            for (int slot = region.present.nextSetBit(0); slot >= 0; slot = region.present.nextSetBit(slot + 1)) {
                int x = rc.chunkX(slot), z = rc.chunkZ(slot);
                a[0]++;
                a[1] += region.size(sizes, slot);
                a[2] = Math.min(a[2], x);
                a[3] = Math.max(a[3], x);
                a[4] = Math.min(a[4], z);
                a[5] = Math.max(a[5], z);
            }
        }
        List<DimensionInfo> result = new ArrayList<>();
        totals.forEach((dim,a) -> result.add(new DimensionInfo(dim,a[0],a[1],(int)a[2],(int)a[3],(int)a[4],(int)a[5])));
        dimensions = List.copyOf(result);
        return result;
    }

    List<ChunkSummary> chunks(String dim, BlobSizeIndex sizes) throws IOException {
        List<ChunkSummary> result = new ArrayList<>();
        for (var entry : regions.entrySet()) {
            Region region = entry.getValue();
            if (!region.terrain || !region.dimension.equals(dim)) continue;
            var rc = AnvilRegionReader.parseRegionCoords(Path.of(entry.getKey()));
            for (int slot = region.present.nextSetBit(0); slot >= 0; slot = region.present.nextSetBit(slot + 1))
                result.add(new ChunkSummary(rc.chunkX(slot), rc.chunkZ(slot), region.size(sizes, slot),
                        region.stamp(slot), region.prefix(slot)));
        }
        return result;
    }

    List<ChunkDiffEntry> diff(MapSnapshot other, String dim, BlobSizeIndex sizes) throws IOException {
        var paths = new HashSet<>(regions.keySet());
        paths.addAll(other.regions.keySet());
        var result = new ArrayList<ChunkDiffEntry>();
        for (String path : paths) {
            Region a = regions.get(path), b = other.regions.get(path);
            Region sample = a != null ? a : b;
            if (!sample.terrain || !sample.dimension.equals(dim)) continue;
            var rc = AnvilRegionReader.parseRegionCoords(Path.of(path));
            BitSet slots = (BitSet) sample.present.clone();
            if (a != null && b != null) slots.or(b.present);
            for (int i = slots.nextSetBit(0); i >= 0; i = slots.nextSetBit(i + 1)) {
                boolean left = a != null && a.present.get(i), right = b != null && b.present.get(i);
                var status = !left ? ChunkDiffEntry.DiffStatus.ADDED : !right ? ChunkDiffEntry.DiffStatus.DELETED
                        : a.same(b, i) ? ChunkDiffEntry.DiffStatus.UNCHANGED : ChunkDiffEntry.DiffStatus.MODIFIED;
                int size = left ? a.size(sizes, i) : 0;
                result.add(new ChunkDiffEntry(rc.chunkX(i), rc.chunkZ(i), status, size,
                        status == ChunkDiffEntry.DiffStatus.UNCHANGED ? size : right ? b.size(sizes,i) : 0,
                        left ? a.stamp(i) : 0, right ? b.stamp(i) : 0));
            }
        }
        return result;
    }
}
