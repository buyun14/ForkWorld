package com.forkworld.core.render;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.ByteArrayKey;
import com.forkworld.core.model.ChunkDiffEntry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;

/** One resumable 256px tile. Each step needs at most one full-resolution leaf in memory. */
public final class TerrainPyramid {
    public static final int MAX_LEVEL = 4;
    private final int[] output = new int[256 * 256];
    private final int level, scale, tx, tz;
    private final long snapshot;
    private final String dimension;
    private final Integer ceiling;
    private int cursor;
    private final Leaf pending = new Leaf();

    private static final class Leaf {
        Map<Long, ByteArrayKey> remaining;
        final Map<Long, ChunkTopDownRenderer.ChunkPixels> surfaces = new java.util.HashMap<>();
        String diskKey;
    }

    public TerrainPyramid(long snapshot, String dimension, int tx, int tz, int level, Integer ceiling) {
        if (level < 0 || level > MAX_LEVEL || Math.abs((long) tx) > 4_000_000 || Math.abs((long) tz) > 4_000_000)
            throw new IllegalArgumentException("Invalid terrain tile");
        this.snapshot = snapshot;
        this.dimension = dimension;
        this.tx = tx;
        this.tz = tz;
        this.level = level;
        this.ceiling = ceiling;
        scale = 1 << level;
        Arrays.fill(output, 0x10151d);
    }

    /** Only the 128px child summary is stored. Coarser levels use exact 2x2 reductions. */
    public static int[] leaf(ForkWorldRepository repo, SurfaceCache cache, long id, String dim, int x, int z,
                             Integer ceiling, boolean summary, Map<Long, ChunkDiffEntry.DiffStatus> overlay)
            throws IOException {
        return renderLeaf(repo, cache, id, dim, x, z, ceiling, summary, overlay, new Leaf(), () -> false);
    }

    private static int[] renderLeaf(ForkWorldRepository repo, SurfaceCache cache, long id, String dim, int x, int z,
            Integer ceiling, boolean summary, Map<Long, ChunkDiffEntry.DiffStatus> overlay, Leaf work,
            java.util.function.BooleanSupplier expired) throws IOException {
        boolean nether = dim.equals("minecraft:the_nether");
        TerrainDisk disk = cache.disk();
        if (work.remaining == null) {
            var hashes = repo.terrainHashes(id, dim, x, z, true);
            if (hashes.isEmpty() && overlay == null) return null;
            if (summary && disk != null && disk.enabled()) {
                work.diskKey = cache.prefix(nether, ceiling) + "leaf/" + fingerprint(hashes);
                byte[] raw = disk.get(work.diskKey, 128 * 128 * 4);
                if (raw != null) {
                    int[] pixels = new int[128 * 128];
                    ByteBuffer.wrap(raw).asIntBuffer().get(pixels);
                    work.diskKey = null;
                    return pixels;
                }
            }
            work.remaining = hashes;
        }
        var batch = repo.readSurfaceBatch(work.remaining, nether, ceiling, cache, expired);
        work.surfaces.putAll(batch);
        batch.keySet().forEach(work.remaining::remove);
        int[] pixels = ChunkTopDownRenderer.tilePixels(x, z, work.surfaces, overlay);
        if (summary) pixels = halve(pixels, 256);
        // A partial preview is only for the requesting browser. Recompute border shading once complete.
        if (work.remaining.isEmpty()) {
            if (work.diskKey != null) {
                var buf = ByteBuffer.allocate(pixels.length * 4);
                buf.asIntBuffer().put(pixels);
                disk.put(work.diskKey, buf.array());
            }
            work.remaining = null;
            work.diskKey = null;
            work.surfaces.clear();
        }
        return pixels;
    }

    private static String fingerprint(Map<Long, ByteArrayKey> hashes) {
        var digest = SurfaceCache.digest();
        var position = ByteBuffer.allocate(8);
        hashes.forEach((pos, hash) -> {
            digest.update(position.putLong(0, pos).array());
            digest.update(hash.bytes());
        });
        return HexFormat.of().formatHex(digest.digest());
    }

    static int[] halve(int[] pixels, int width) {
        int[] result = new int[pixels.length / 4];
        for (int z = 0, i = 0; z < width; z += 2) {
            for (int x = 0; x < width; x += 2) {
                int p = z * width + x;
                int a = pixels[p], b = pixels[p + 1], c = pixels[p + width], d = pixels[p + width + 1];
                int rb = (a & 0xff00ff) + (b & 0xff00ff) + (c & 0xff00ff) + (d & 0xff00ff);
                int g = (a & 0xff00) + (b & 0xff00) + (c & 0xff00) + (d & 0xff00);
                result[i++] = ((rb >>> 2) & 0xff00ff) | ((g >>> 2) & 0xff00);
            }
        }
        return result;
    }

    public boolean advance(ForkWorldRepository repo, SurfaceCache cache,
                           Map<Long, ChunkDiffEntry.DiffStatus> overlay, long budgetNanos) throws IOException {
        long start = System.nanoTime();
        int width = 256 / scale;
        while (cursor < scale * scale) {
            int dx = cursor % scale, dz = cursor / scale;
            int[] part = renderLeaf(repo, cache, snapshot, dimension, tx * scale + dx, tz * scale + dz,
                    ceiling, level > 0, overlay, pending, () -> System.nanoTime() - start >= budgetNanos);
            if (part != null) {
                for (int i = 1; i < level; i++) part = halve(part, 256 >> i);
                for (int row = 0; row < width; row++)
                    System.arraycopy(part, row * width, output, (dz * width + row) * 256 + dx * width, width);
            }
            if (pending.remaining != null) return false;
            cursor++;
            if (System.nanoTime() - start >= budgetNanos) break;
        }
        return cursor == scale * scale;
    }

    public byte[] png() throws IOException { return PngEncoder.encodeRgb(256, 256, output); }
}
