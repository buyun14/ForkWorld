package com.forkworld.core.render;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Fast, zero-dependency binary NBT parser tailored for Minecraft chunk rendering & inspection.
 * Reads block and biome palettes, WORLD_SURFACE and OCEAN_FLOOR.
 */
public final class MinimalNbtReader {
    private static final int TAG_END = 0;
    private static final int TAG_BYTE = 1;
    private static final int TAG_SHORT = 2;
    private static final int TAG_INT = 3;
    private static final int TAG_LONG = 4;
    private static final int TAG_FLOAT = 5;
    private static final int TAG_DOUBLE = 6;
    private static final int TAG_BYTE_ARRAY = 7;
    private static final int TAG_STRING = 8;
    private static final int TAG_LIST = 9;
    private static final int TAG_COMPOUND = 10;
    private static final int TAG_INT_ARRAY = 11;
    private static final int TAG_LONG_ARRAY = 12;

    private final byte[] data;
    private int pos;

    private MinimalNbtReader(byte[] data) {
        this.data = data;
        this.pos = 0;
    }

    public record SectionData(int sectionY, List<String> palette, long[] states, List<String> biomes, long[] biomeData) {
        public String biome(int x, int y, int z) {
            if (biomes.isEmpty()) return "";
            if (biomes.size() == 1) return biomes.getFirst();
            int bits = 32 - Integer.numberOfLeadingZeros(biomes.size() - 1);
            int per = 64 / bits;
            int i = ((y & 15) >> 2) * 16 + (z >> 2) * 4 + (x >> 2);
            if (biomeData == null || i / per >= biomeData.length) return "";
            int slot = (int) (biomeData[i / per] >>> (i % per * bits)) & ((1 << bits) - 1);
            return slot < biomes.size() ? biomes.get(slot) : "";
        }

        public String blockAt(int localX, int yInSection, int localZ) {
            if (palette.isEmpty()) {
                return "minecraft:air";
            }
            if (palette.size() == 1 || states == null || states.length == 0) {
                return palette.get(0);
            }
            int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
            int valuesPerLong = 64 / bits;
            int index = (yInSection << 8) | (localZ << 4) | localX;
            int longIdx = index / valuesPerLong;
            if (longIdx >= states.length) {
                return "minecraft:air";
            }
            int bitOffset = (index % valuesPerLong) * bits;
            long mask = (1L << bits) - 1L;
            int paletteIdx = (int) ((states[longIdx] >>> bitOffset) & mask);
            if (paletteIdx < 0 || paletteIdx >= palette.size()) {
                return "minecraft:air";
            }
            return palette.get(paletteIdx);
        }
    }

    public record ParsedChunk(
            int xPos,
            int zPos,
            int minSectionY,
            long lastUpdate,
            int blockEntityCount,
            long[] worldSurface, long[] oceanFloor,
            List<SectionData> sections
    ) {
    }

    public static ParsedChunk parseChunk(byte[] rawNbt) {
        if (rawNbt == null || rawNbt.length < 3) {
            return new ParsedChunk(0, 0, -4, 0, 0, null, null, List.of());
        }
        MinimalNbtReader r = new MinimalNbtReader(rawNbt);
        int rootType = r.readUnsignedByte();
        if (rootType != TAG_COMPOUND) {
            return new ParsedChunk(0, 0, -4, 0, 0, null, null, List.of());
        }
        r.skipString(); // root name

        int xPos = 0, zPos = 0, minY = -4, beCount = 0;
        long lastUpdate = 0;
        long[][] heights = new long[2][];
        List<SectionData> sections = new ArrayList<>();

        while (r.pos < r.data.length) {
            int tag = r.readUnsignedByte();
            if (tag == TAG_END) break;
            String name = r.readString();
            switch (name) {
                case "xPos" -> xPos = (tag == TAG_INT) ? r.readInt() : r.skipReturnInt(tag);
                case "zPos" -> zPos = (tag == TAG_INT) ? r.readInt() : r.skipReturnInt(tag);
                case "yPos" -> minY = (tag == TAG_INT) ? r.readInt() : r.skipReturnInt(tag);
                case "LastUpdate" -> {
                    if (tag == TAG_LONG) lastUpdate = r.readLong();
                    else r.skip(tag);
                }
                case "block_entities" -> {
                    if (tag == TAG_LIST) {
                        int et = r.readUnsignedByte();
                        int n = r.readInt();
                        beCount = Math.max(0, n);
                        for (int i = 0; i < n; i++) r.skip(et);
                    } else r.skip(tag);
                }
                case "Heightmaps" -> {
                    if (tag == TAG_COMPOUND) {
                        r.readHeightmaps(heights);
                    } else r.skip(tag);
                }
                case "sections" -> {
                    if (tag == TAG_LIST) {
                        sections = r.readSections();
                    } else r.skip(tag);
                }
                default -> r.skip(tag);
            }
        }
        return new ParsedChunk(xPos, zPos, minY, lastUpdate, beCount, heights[0], heights[1], sections);
    }

    private void readHeightmaps(long[][] heights) {
        while (pos < data.length) {
            int tag = readUnsignedByte();
            if (tag == TAG_END) break;
            String name = readString();
            if ("WORLD_SURFACE".equals(name) && tag == TAG_LONG_ARRAY) {
                heights[0] = readLongArray();
            } else if ("OCEAN_FLOOR".equals(name) && tag == TAG_LONG_ARRAY) {
                heights[1] = readLongArray();
            } else {
                skip(tag);
            }
        }
    }

    private List<SectionData> readSections() {
        int elemType = readUnsignedByte();
        int count = readInt();
        if (elemType != TAG_COMPOUND || count <= 0) {
            for (int i = 0; i < count; i++) skip(elemType);
            return Collections.emptyList();
        }
        List<SectionData> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int secY = 0;
            List<String> palette = Collections.emptyList();
            long[] states = null, biomeData = null;
            List<String> biomes = List.of();
            while (pos < data.length) {
                int t = readUnsignedByte();
                if (t == TAG_END) break;
                String name = readString();
                if ("Y".equals(name) && t == TAG_BYTE) {
                    secY = data[pos++]; // signed byte
                } else if (("block_states".equals(name) || "biomes".equals(name)) && t == TAG_COMPOUND) {
                    List<String> p = Collections.emptyList();
                    long[] d = null;
                    while (pos < data.length) {
                        int bt = readUnsignedByte();
                        if (bt == TAG_END) break;
                        String bname = readString();
                        if ("palette".equals(bname) && bt == TAG_LIST) {
                            p = readPaletteList();
                        } else if ("data".equals(bname) && bt == TAG_LONG_ARRAY) {
                            d = readLongArray();
                        } else {
                            skip(bt);
                        }
                    }
                    if ("biomes".equals(name)) {
                        biomes = p;
                        biomeData = d;
                    } else {
                        palette = p;
                        states = d;
                    }
                } else {
                    skip(t);
                }
            }
            if (!palette.isEmpty()) {
                out.add(new SectionData(secY, palette, states, biomes, biomeData));
            }
        }
        return out;
    }

    private List<String> readPaletteList() {
        int elemType = readUnsignedByte();
        int count = readInt();
        if (count <= 0) {
            return Collections.emptyList();
        }
        // MC 26.3 compact format: sections without block-state properties store palette as TAG_STRING list directly
        if (elemType == TAG_STRING) {
            List<String> names = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                names.add(readString());
            }
            return names;
        }
        if (elemType != TAG_COMPOUND) {
            for (int i = 0; i < count; i++) skip(elemType);
            return Collections.emptyList();
        }
        List<String> names = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String blockName = "minecraft:air";
            while (pos < data.length) {
                int t = readUnsignedByte();
                if (t == TAG_END) break;
                String k = readString();
                // 26.3 compound palettes use id; also accept compact and legacy names.
                if ((k.isEmpty() || "id".equals(k) || "Name".equals(k)) && t == TAG_STRING) {
                    blockName = readString();
                } else {
                    skip(t);
                }
            }
            names.add(blockName);
        }
        return names;
    }

    private int skipReturnInt(int tag) {
        skip(tag);
        return 0;
    }

    private int readUnsignedByte() {
        if (pos >= data.length) return 0;
        return data[pos++] & 0xFF;
    }

    private int readShortUnsigned() {
        if (pos + 2 > data.length) {
            pos = data.length;
            return 0;
        }
        int v = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
        pos += 2;
        return v;
    }

    private int readInt() {
        if (pos + 4 > data.length) {
            pos = data.length;
            return 0;
        }
        int v = ((data[pos] & 0xFF) << 24)
                | ((data[pos + 1] & 0xFF) << 16)
                | ((data[pos + 2] & 0xFF) << 8)
                | (data[pos + 3] & 0xFF);
        pos += 4;
        return v;
    }

    private long readLong() {
        if (pos + 8 > data.length) {
            pos = data.length;
            return 0L;
        }
        long v = ((long) (data[pos] & 0xFF) << 56)
                | ((long) (data[pos + 1] & 0xFF) << 48)
                | ((long) (data[pos + 2] & 0xFF) << 40)
                | ((long) (data[pos + 3] & 0xFF) << 32)
                | ((long) (data[pos + 4] & 0xFF) << 24)
                | ((long) (data[pos + 5] & 0xFF) << 16)
                | ((long) (data[pos + 6] & 0xFF) << 8)
                | (data[pos + 7] & 0xFF);
        pos += 8;
        return v;
    }

    private long[] readLongArray() {
        int n = readInt();
        if (n <= 0 || pos + (long) n * 8L > data.length) {
            return new long[0];
        }
        long[] arr = new long[n];
        for (int i = 0; i < n; i++) {
            arr[i] = readLong();
        }
        return arr;
    }

    private String readString() {
        int len = readShortUnsigned();
        if (pos + len > data.length) {
            pos = data.length;
            return "";
        }
        String s = new String(data, pos, len, StandardCharsets.UTF_8);
        pos += len;
        return s;
    }

    private void skipString() {
        int len = readShortUnsigned();
        pos = Math.min(data.length, pos + len);
    }

    private void skip(int tag) {
        switch (tag) {
            case TAG_BYTE -> pos = Math.min(data.length, pos + 1);
            case TAG_SHORT -> pos = Math.min(data.length, pos + 2);
            case TAG_INT, TAG_FLOAT -> pos = Math.min(data.length, pos + 4);
            case TAG_LONG, TAG_DOUBLE -> pos = Math.min(data.length, pos + 8);
            case TAG_BYTE_ARRAY -> {
                int n = readInt();
                if (n > 0) pos = Math.min(data.length, pos + n);
            }
            case TAG_STRING -> skipString();
            case TAG_LIST -> {
                int et = readUnsignedByte();
                int n = readInt();
                for (int i = 0; i < n && pos < data.length; i++) skip(et);
            }
            case TAG_COMPOUND -> {
                while (pos < data.length) {
                    int ct = readUnsignedByte();
                    if (ct == TAG_END) break;
                    skipString();
                    skip(ct);
                }
            }
            case TAG_INT_ARRAY -> {
                int n = readInt();
                if (n > 0) pos = Math.min(data.length, pos + n * 4);
            }
            case TAG_LONG_ARRAY -> {
                int n = readInt();
                if (n > 0) pos = Math.min(data.length, pos + n * 8);
            }
            default -> {
            }
        }
    }
}
