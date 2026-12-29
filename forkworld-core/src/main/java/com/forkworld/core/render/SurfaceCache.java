package com.forkworld.core.render;

import com.forkworld.core.model.ByteArrayKey;
import com.forkworld.core.render.ChunkTopDownRenderer.ChunkPixels;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** One cache per palette generation. Only immutable, unshaded surfaces are shared. */
public final class SurfaceCache {
    private record Key(ByteArrayKey hash, boolean nether, Integer ceiling) {}
    private final TerrainDisk disk;
    private final String revision;
    private final boolean tint, water;
    private final LinkedHashMap<Key, ChunkPixels> entries = new LinkedHashMap<>(64, .75f, true);
    private final Map<String, Integer> colors;
    private final int capacity;
    private long hits, misses;

    public SurfaceCache(Map<String, Integer> colors, long bytes) {
        this(colors, bytes, null, true, true);
    }

    public SurfaceCache(Map<String, Integer> colors, long bytes, TerrainDisk disk, boolean tint, boolean water) {
        this.colors = Map.copyOf(colors);
        this.disk = disk;
        this.tint = tint;
        this.water = water;
        var digest = digest();
        new TreeMap<>(colors).forEach((name, color) -> {
            digest.update(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(ByteBuffer.allocate(4).putInt(color).array());
        });
        revision = "v2/" + tint + "/" + water + "/" + HexFormat.of().formatHex(digest.digest()) + "/";
        // 1536 bytes for pixels and heights, plus keys, arrays and LRU overhead.
        capacity = Math.toIntExact(bytes / 2048);
    }

    public static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public String prefix(boolean nether, Integer ceiling) {
        return revision + nether + "/" + ceiling + "/";
    }

    public TerrainDisk disk() { return disk; }

    public ChunkPixels lookup(ByteArrayKey hash, boolean nether, Integer ceiling) {
        Key key = new Key(hash, nether, ceiling);
        ChunkPixels pixels;
        synchronized (this) { pixels = entries.get(key); }
        if (pixels == null && disk != null && disk.enabled()) {
            byte[] raw = disk.get(prefix(nether, ceiling) + hash.toHex(), 1536);
            if (raw != null) {
                ByteBuffer buf = ByteBuffer.wrap(raw);
                pixels = new ChunkPixels(new int[256], new short[256]);
                for (int i = 0; i < 256; i++) pixels.rgb256()[i] = buf.getInt();
                for (int i = 0; i < 256; i++) pixels.heights256()[i] = buf.getShort();
                retain(key, pixels);
            }
        }
        synchronized (this) {
            if (pixels != null) hits++;
            else misses++;
        }
        return pixels;
    }

    private synchronized void retain(Key key, ChunkPixels pixels) {
        if (capacity == 0) return;
        entries.put(key, pixels);
        if (entries.size() > capacity) entries.pollFirstEntry();
    }

    public ChunkPixels render(ByteArrayKey hash, boolean nether, Integer ceiling, byte[] nbt) {
        ChunkPixels pixels = ChunkTopDownRenderer.surface(nbt, nether, colors, ceiling, tint, water);
        retain(new Key(hash, nether, ceiling), pixels);
        if (disk != null && disk.enabled()) {
            ByteBuffer buf = ByteBuffer.allocate(1536);
            for (int color : pixels.rgb256()) buf.putInt(color);
            for (short height : pixels.heights256()) buf.putShort(height);
            disk.put(prefix(nether, ceiling) + hash.toHex(), buf.array());
        }
        return pixels;
    }

    public synchronized Map<String, Long> stats() {
        return Map.of("hits", hits, "misses", misses, "entries", (long) entries.size(),
                "capacity", (long) capacity, "diskHits", disk == null ? 0L : disk.hits(),
                "diskWrites", disk == null ? 0L : disk.writes(), "diskQueued", disk == null ? 0L : (long) disk.queued(),
                "diskDropped", disk == null ? 0L : disk.drops(), "diskEnabled", disk != null && disk.enabled() ? 1L : 0L);
    }
}
