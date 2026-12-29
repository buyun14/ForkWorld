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
        return shade(surface(rawChunkNbt, isNether, colors), null, null);
    }

    // Keep lighting out of the content cache: adjacent chunks can change independently.
    static ChunkPixels surface(byte[] rawChunkNbt, boolean isNether, Map<String, Integer> colors) {
        return surface(rawChunkNbt, isNether, colors, null, true, true);
    }

    static ChunkPixels surface(byte[] rawChunkNbt, boolean isNether, Map<String, Integer> colors,
                               Integer ceiling, boolean tint, boolean water) {
        int[] rgb = new int[256];
        short[] heights = new short[256];
        Arrays.fill(rgb, 0x1E232D);

        MinimalNbtReader.ParsedChunk chunk = MinimalNbtReader.parseChunk(rawChunkNbt);
        if (chunk.sections().isEmpty()) {
            return new ChunkPixels(rgb, heights);
        }

        Section[] byY = new Section[256]; // section Y is a signed byte
        int maxSecY = Integer.MIN_VALUE;
        int minSecY = Integer.MAX_VALUE;
        for (MinimalNbtReader.SectionData s : chunk.sections()) {
            byY[s.sectionY() + 128] = new Section(s, colors);
            if (s.sectionY() > maxSecY) maxSecY = s.sectionY();
            if (s.sectionY() < minSecY) minSecY = s.sectionY();
        }
        int baseWorldY = chunk.minSectionY() * 16;
        long[] ws = chunk.worldSurface();
        int bits = isNether || ws == null ? 0 : heightBits(ws.length);

        long[] floor = chunk.oceanFloor();
        int floorBits = floor == null ? 0 : heightBits(floor.length);
        int top = (maxSecY << 4) + 15;
        if (ceiling != null) top = Math.min(top, ceiling);
        else if (isNether) top = Math.min(top, 118);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int idx = (z << 4) | x;
                int foundBlock = -1;
                int foundY = baseWorldY;

                if (bits != 0) {
                    int hVal = getHeightmapValue(ws, idx, bits);
                    int surfaceY = Math.min(top, baseWorldY + hVal - 1);
                    // Check surfaceY and a few blocks below in case of air/water mismatch
                    for (int y = surfaceY; y >= surfaceY - 4; y--) {
                        int b = blockAt(byY, x, y, z);
                        if (b >= 0) {
                            foundBlock = b;
                            foundY = y;
                            break;
                        }
                    }
                }

                if (foundBlock < 0) {
                    int startY = top;
                    int endY = minSecY << 4;
                    boolean passedAir = !isNether || ceiling != null;
                    for (int y = startY; y >= endY; y--) {
                        int b = blockAt(byY, x, y, z);
                        if (b < 0) {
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
                if (foundBlock < 0) continue;
                Section section = byY[(foundY >> 4) + 128];
                String name = section.data.blockAt(x, foundY & 15, z);
                boolean liquid = name.equals("minecraft:water") || name.equals("minecraft:bubble_column");
                boolean leaves = name.endsWith("_leaves");
                if (tint && (liquid || leaves || name.endsWith("grass") || name.equals("minecraft:grass_block"))) {
                    foundBlock = biomeColor(foundBlock, section.data.biome(x, foundY, z), liquid);
                }
                if (liquid && water) {
                    int bed = floorBits == 0 ? foundY : baseWorldY + getHeightmapValue(floor, idx, floorBits) - 1;
                    if (bed >= foundY || bed < (minSecY << 4)) {
                        // Missing or unsuitable heightmap. Bound the fallback in deep oceans.
                        bed = foundY - 1;
                        while (foundY - bed <= 12 && isWater(byY, x, bed, z)) bed--;
                    }
                    int depth = foundY - bed;
                    int bottom = depth <= 8 ? blockAt(byY, x, bed, z) : -1;
                    if (bottom >= 0) foundBlock = BlockColorPalette.blend(foundBlock, bottom, 0.48f - depth * 0.055f);
                    foundBlock = BlockColorPalette.shade(foundBlock, 1.08f - Math.min(depth, 16) * 0.026f);
                } else if (leaves || name.endsWith("glass") || name.endsWith(":ice") || name.endsWith("_grass")
                        || name.endsWith("torch") || name.endsWith("glass_pane")) {
                    for (int dy = 1; dy <= 6; dy++) {
                        int under = blockAt(byY, x, foundY - dy, z);
                        if (under < 0) continue;
                        float alpha = leaves ? 0.18f : name.endsWith("_grass") || name.endsWith("torch") ? 0.72f : 0.45f;
                        foundBlock = BlockColorPalette.blend(foundBlock, under, alpha);
                        break;
                    }
                }
                rgb[idx] = foundBlock;
            }
        }
        return new ChunkPixels(rgb, heights);
    }

    private static boolean isWater(Section[] byY, int x, int y, int z) {
        if (blockAt(byY, x, y, z) < 0) return false;
        String id = byY[(y >> 4) + 128].data.blockAt(x, y & 15, z);
        return id.equals("minecraft:water") || id.equals("minecraft:bubble_column");
    }

    // Approximate biome tints. Preserve resource-pack colors for unknown or modded biomes.
    private static int biomeColor(int rgb, String biome, boolean water) {
        int tint = switch (biome) {
            case "minecraft:swamp", "minecraft:mangrove_swamp" -> water ? 0x617b64 : 0x647535;
            case "minecraft:desert", "minecraft:savanna", "minecraft:badlands" -> water ? 0x3f76e4 : 0xbfb755;
            case "minecraft:taiga", "minecraft:snowy_taiga", "minecraft:snowy_plains",
                    "minecraft:frozen_ocean", "minecraft:cold_ocean" -> water ? 0x3655bc : 0x80b497;
            case "minecraft:cherry_grove" -> water ? 0x5db7ef : 0xb6db61;
            case "minecraft:jungle", "minecraft:bamboo_jungle", "minecraft:warm_ocean",
                    "minecraft:lukewarm_ocean" -> water ? 0x43d5ee : 0x41b42b;
            case "minecraft:plains", "minecraft:forest", "minecraft:river" -> water ? 0x3f76e4 : 0x91bd59;
            default -> -1;
        };
        return tint < 0 ? rgb : BlockColorPalette.blend(rgb, tint, 0.62f);
    }

    static ChunkPixels shade(ChunkPixels center, ChunkPixels north, ChunkPixels west) {
        int[] rgb = center.rgb256;
        short[] heights = center.heights256;
        int[] shaded = new int[256];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int idx = (z << 4) | x;
                int h = heights[idx];
                int hN = z > 0 ? heights[idx - 16] : north == null ? h : north.heights256[240 + x];
                int hW = x > 0 ? heights[idx - 1] : west == null ? h : west.heights256[idx + 15];
                float slope = (h - hN) * 0.6f + (h - hW) * 0.4f;
                float factor = Math.clamp(1f + 0.12f * slope, 0.72f, 1.24f);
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
        Map<Long, ChunkPixels> surfaces = new HashMap<>();
        chunkNbts.forEach((key, nbt) -> surfaces.put(key, surface(nbt, isNether, colors)));
        return composeTile(tileX, tileZ, surfaces, diffOverlay);
    }

    public static byte[] composeTile(int tileX, int tileZ, Map<Long, ChunkPixels> surfaces,
            Map<Long, ChunkDiffEntry.DiffStatus> diffOverlay) throws IOException {
        return PngEncoder.encodeRgb(TILE_SIZE, TILE_SIZE, tilePixels(tileX, tileZ, surfaces, diffOverlay));
    }

    public static int[] tilePixels(int tileX, int tileZ, Map<Long, ChunkPixels> surfaces,
            Map<Long, ChunkDiffEntry.DiffStatus> diffOverlay) {
        int[] pixels = new int[TILE_SIZE * TILE_SIZE];
        Arrays.fill(pixels, EMPTY_BG);

        int baseCx = tileX * TILE_CHUNKS;
        int baseCz = tileZ * TILE_CHUNKS;

        for (int cz = 0; cz < TILE_CHUNKS; cz++) {
            for (int cx = 0; cx < TILE_CHUNKS; cx++) {
                long key = packKey(baseCx + cx, baseCz + cz);
                ChunkPixels center = surfaces.get(key);
                ChunkDiffEntry.DiffStatus status = diffOverlay == null ? null : diffOverlay.get(key);

                int[] chunkRgb = null;
                if (center != null) {
                    chunkRgb = shade(center, surfaces.get(packKey(baseCx + cx, baseCz + cz - 1)),
                            surfaces.get(packKey(baseCx + cx - 1, baseCz + cz))).rgb256();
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
        return pixels;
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

    // Resolve each used palette entry once. Underground palettes often stay untouched.
    private static final class Section {
        final MinimalNbtReader.SectionData data;
        final int bits, perLong, mask;
        final Map<String, Integer> colors;
        int[] rgb;

        Section(MinimalNbtReader.SectionData data, Map<String, Integer> colors) {
            this.data = data;
            this.colors = colors;
            bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(data.palette().size() - 1));
            perLong = 64 / bits;
            mask = (1 << bits) - 1;
        }

        int color(int index) {
            int slot = 0;
            long[] states = data.states();
            if (data.palette().size() > 1 && states != null && states.length > 0) {
                if (index / perLong >= states.length) return -1;
                slot = (int) (states[index / perLong] >>> (index % perLong * bits)) & mask;
            }
            if (slot >= data.palette().size()) return -1;
            if (rgb == null) {
                rgb = new int[data.palette().size()];
                Arrays.fill(rgb, -2);
            }
            if (rgb[slot] == -2) {
                String name = data.palette().get(slot);
                Integer sampled = colors.get(name);
                rgb[slot] = BlockColorPalette.isAir(name) ? -1
                        : (sampled == null ? BlockColorPalette.colorOf(name) : sampled) & 0xffffff;
            }
            return rgb[slot];
        }
    }

    private static int blockAt(Section[] byY, int x, int y, int z) {
        int index = (y >> 4) + 128;
        Section section = index >= 0 && index < byY.length ? byY[index] : null;
        return section == null ? -1 : section.color(((y & 15) << 8) | (z << 4) | x);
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
