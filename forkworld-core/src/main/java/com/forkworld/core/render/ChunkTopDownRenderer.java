package com.forkworld.core.render;

import com.forkworld.core.model.ChunkDiffEntry;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Pure-Java top-down terrain and diff tile renderer working directly on uncompressed MC chunk NBT.
 * Renders 16x16 pixels per chunk (1 pixel per block) with NW-to-SE elevation hill-shading.
 */
public final class ChunkTopDownRenderer {
    public static final int TILE_CHUNKS = 16; // 16x16 chunks per tile
    public static final int TILE_SIZE = TILE_CHUNKS * 16; // 256x256 px (1 block per pixel)
    private static final int EMPTY_BG = 0x0F131A;

    private ChunkTopDownRenderer() {
    }

    public record ChunkPixels(int[] rgb256, short[] heights256) {
    }

    public static ChunkPixels renderChunk16x16(byte[] rawChunkNbt, boolean isNether) {
        return renderChunk16x16(rawChunkNbt, isNether, Map.of());
    }

    public static ChunkPixels renderChunk16x16(byte[] rawChunkNbt, boolean isNether, Map<String, Integer> colors) {
        int[] rgb = new int[256];
        short[] heights = new short[256];
        Arrays.fill(rgb, 0x1E232D);

        MinimalNbtReader.ParsedChunk chunk = MinimalNbtReader.parseChunk(rawChunkNbt);
        if (chunk.sections().isEmpty()) {
            return new ChunkPixels(rgb, heights);
        }

        Map<Integer, MinimalNbtReader.SectionData> byY = new HashMap<>(chunk.sections().size() * 2);
        int maxSecY = Integer.MIN_VALUE;
        int minSecY = Integer.MAX_VALUE;
        for (MinimalNbtReader.SectionData s : chunk.sections()) {
            byY.put(s.sectionY(), s);
            if (s.sectionY() > maxSecY) maxSecY = s.sectionY();
            if (s.sectionY() < minSecY) minSecY = s.sectionY();
        }
        int baseWorldY = chunk.minSectionY() * 16;
        long[] ws = chunk.worldSurface();
        int bits = isNether || ws == null ? 0 : heightBits(ws.length);

        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int idx = (z << 4) | x;
                String foundBlock = null;
                int foundY = baseWorldY;

                if (bits != 0) {
                    int hVal = getHeightmapValue(ws, idx, bits);
                    int surfaceY = baseWorldY + hVal - 1;
                    // Check surfaceY and a few blocks below in case of air/water mismatch
                    for (int y = surfaceY; y >= surfaceY - 4; y--) {
                        String b = blockAt(byY, x, y, z);
                        if (b != null && !BlockColorPalette.isAir(b)) {
                            foundBlock = b;
                            foundY = y;
                            break;
                        }
                    }
                }

                if (foundBlock == null) {
                    int startY = isNether ? Math.min(118, (maxSecY << 4) + 15) : (maxSecY << 4) + 15;
                    int endY = minSecY << 4;
                    boolean passedAir = !isNether;
                    for (int y = startY; y >= endY; y--) {
                        String b = blockAt(byY, x, y, z);
                        if (b == null || BlockColorPalette.isAir(b)) {
                            passedAir = true;
                            continue;
                        }
                        if (passedAir) {
                            foundBlock = b;
                            foundY = y;
                            break;
                        }
                    }
                }

                heights[idx] = (short) foundY;
                Integer sampled = foundBlock == null ? null : colors.get(foundBlock);
                rgb[idx] = sampled != null ? sampled : foundBlock == null ? 0x1E232D : BlockColorPalette.colorOf(foundBlock);
            }
        }

        // Apply subtle elevation hill-shading (compare north/west neighbor)
        int[] shaded = new int[256];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int idx = (z << 4) | x;
                int h = heights[idx];
                int hN = z > 0 ? heights[((z - 1) << 4) | x] : h;
                int hW = x > 0 ? heights[(z << 4) | (x - 1)] : h;
                int slope = (h - hN) + (h - hW);
                float factor = 1.0f;
                if (slope > 0) factor = 1.14f;
                else if (slope < 0) factor = 0.84f;
                shaded[idx] = BlockColorPalette.shade(rgb[idx], factor);
            }
        }
        return new ChunkPixels(shaded, heights);
    }

    public static byte[] renderSingleChunkPng(byte[] rawChunkNbt, boolean isNether) throws IOException {
        return renderSingleChunkPng(rawChunkNbt, isNether, Map.of());
    }

    public static byte[] renderSingleChunkPng(byte[] rawChunkNbt, boolean isNether, Map<String, Integer> colors) throws IOException {
        ChunkPixels cp = renderChunk16x16(rawChunkNbt, isNether, colors);
        // Upscale 8x to 128x128 for crisp preview in inspector drawer
        int scale = 8;
        int dim = 16 * scale;
        int[] big = new int[dim * dim];
        for (int y = 0; y < dim; y++) {
            int sy = y / scale;
            for (int x = 0; x < dim; x++) {
                big[y * dim + x] = cp.rgb256[(sy << 4) | (x / scale)];
            }
        }
        return PngEncoder.encodeRgb(dim, dim, big);
    }

    /**
     * Renders a 256x256 PNG tile covering chunks [tileX*16 .. tileX*16+15, tileZ*16 .. tileZ*16+15].
     * key format in chunkNbts / diffMap: ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL).
     */
    public static byte[] renderTilePng(
            int tileX,
            int tileZ,
            Map<Long, byte[]> chunkNbts,
            boolean isNether,
            Map<Long, ChunkDiffEntry.DiffStatus> diffOverlay
    ) throws IOException {
        return renderTilePng(tileX, tileZ, chunkNbts, isNether, diffOverlay, Map.of());
    }

    public static byte[] renderTilePng(int tileX, int tileZ, Map<Long, byte[]> chunkNbts,
            boolean isNether, Map<Long, ChunkDiffEntry.DiffStatus> diffOverlay,
            Map<String, Integer> colors) throws IOException {
        int[] pixels = new int[TILE_SIZE * TILE_SIZE];
        Arrays.fill(pixels, EMPTY_BG);

        int baseCx = tileX * TILE_CHUNKS;
        int baseCz = tileZ * TILE_CHUNKS;

        for (int cz = 0; cz < TILE_CHUNKS; cz++) {
            for (int cx = 0; cx < TILE_CHUNKS; cx++) {
                long key = packKey(baseCx + cx, baseCz + cz);
                byte[] nbt = chunkNbts.get(key);
                ChunkDiffEntry.DiffStatus status = diffOverlay == null ? null : diffOverlay.get(key);

                int[] chunkRgb = null;
                if (nbt != null) {
                    chunkRgb = renderChunk16x16(nbt, isNether, colors).rgb256();
                } else if (status != ChunkDiffEntry.DiffStatus.DELETED) {
                    // Subtle checkerboard for ungenerated empty chunks
                    int bg = ((cx + cz) & 1) == 0 ? 0x10151D : 0x141A24;
                    fillChunk(pixels, cx * 16, cz * 16, bg);
                    continue;
                }

                int destX = cx * 16;
                int destZ = cz * 16;
                for (int lz = 0; lz < 16; lz++) {
                    int row = (destZ + lz) * TILE_SIZE + destX;
                    for (int lx = 0; lx < 16; lx++) {
                        int c = chunkRgb != null ? chunkRgb[(lz << 4) | lx] : 0x2A181C;
                        if (status != null && status != ChunkDiffEntry.DiffStatus.UNCHANGED) {
                            boolean border = lx == 0 || lx == 15 || lz == 0 || lz == 15;
                            int tint = switch (status) {
                                case ADDED -> 0x22C55E;
                                case MODIFIED -> 0xF59E0B;
                                case DELETED -> 0xEF4444;
                                default -> c;
                            };
                            c = BlockColorPalette.blend(c, tint, border ? 0.78f : 0.25f);
                        }
                        pixels[row + lx] = c;
                    }
                }
            }
        }
        return PngEncoder.encodeRgb(TILE_SIZE, TILE_SIZE, pixels);
    }

    public static long packKey(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    private static void fillChunk(int[] pixels, int destX, int destZ, int color) {
        for (int lz = 0; lz < 16; lz++) {
            int row = (destZ + lz) * TILE_SIZE + destX;
            Arrays.fill(pixels, row, row + 16, color);
        }
    }

    private static String blockAt(Map<Integer, MinimalNbtReader.SectionData> byY, int x, int worldY, int z) {
        MinimalNbtReader.SectionData sec = byY.get(worldY >> 4);
        if (sec == null) return null;
        return sec.blockAt(x, worldY & 15, z);
    }

    // Non-spanning height maps hold 256 entries, each encoding 0..dimensionHeight.
    // 11 and 12 bits share the same array length: use section scans in ambiguous cases.
    static int heightBits(int longs) {
        return switch (longs) {
            case 22 -> 5;
            case 26 -> 6;
            case 29 -> 7;
            case 32 -> 8;
            case 37 -> 9;
            case 43 -> 10;
            default -> 0;
        };
    }

    static int getHeightmapValue(long[] packed, int index, int bits) {
        int perLong = 64 / bits;
        return (int) ((packed[index / perLong] >>> ((index % perLong) * bits)) & ((1L << bits) - 1));
    }
}
