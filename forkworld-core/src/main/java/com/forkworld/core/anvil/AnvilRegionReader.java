package com.forkworld.core.anvil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Low-level reader for Minecraft Anvil region files (.mca) and companion external
 * chunk files (c.x.z.mcc). Decompresses chunks to raw NBT payload bytes so CAS
 * hashing is immune to sector relocation, timestamp changes, and .mca/.mcc migration.
 */
public final class AnvilRegionReader {
    public static final int SECTOR_BYTES = 4096;
    public static final int HEADER_BYTES = 8192;
    public static final int SLOT_COUNT = 1024;
    public static final int REGION_SIZE = 32;

    private static final Pattern REGION_FILE_PATTERN = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.mca$");

    private AnvilRegionReader() {
    }

    public record RegionCoords(int regionX, int regionZ) {
        public int chunkX(int slotIndex) {
            return (regionX << 5) + (slotIndex & 31);
        }

        public int chunkZ(int slotIndex) {
            return (regionZ << 5) + (slotIndex >>> 5);
        }
    }

    public record ChunkEntry(int slotIndex, int origCodec, int timestamp, byte[] rawBytes) {
    }

    public record ReadResult(byte[] header, BitSet presentSlots, Map<Integer, ChunkEntry> chunks) {
    }

    public static RegionCoords parseRegionCoords(Path mcaPath) {
        String name = mcaPath.getFileName().toString();
        Matcher m = REGION_FILE_PATTERN.matcher(name);
        if (!m.matches()) {
            throw new IllegalArgumentException("Not a valid Anvil region filename: " + name);
        }
        return new RegionCoords(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
    }

    public static boolean isRegionFileName(String name) {
        return REGION_FILE_PATTERN.matcher(name).matches();
    }

    public static int slotIndex(int chunkX, int chunkZ) {
        return (chunkX & 31) + ((chunkZ & 31) << 5);
    }

    /**
     * Reads the 8192-byte Anvil header (4096 location table + 4096 timestamp table).
     * Files smaller than 8192 bytes are returned as an all-zero header (empty region).
     */
    public static byte[] readHeader(Path mcaPath) throws IOException {
        byte[] header = new byte[HEADER_BYTES];
        try (FileChannel ch = FileChannel.open(mcaPath, StandardOpenOption.READ)) {
            if (ch.size() < HEADER_BYTES) {
                return header;
            }
            ByteBuffer buf = ByteBuffer.wrap(header);
            while (buf.hasRemaining()) {
                int r = ch.read(buf);
                if (r < 0) {
                    break;
                }
            }
        }
        return header;
    }

    public static int getLocation(byte[] header, int slot) {
        int off = slot * 4;
        return ((header[off] & 0xFF) << 24)
                | ((header[off + 1] & 0xFF) << 16)
                | ((header[off + 2] & 0xFF) << 8)
                | (header[off + 3] & 0xFF);
    }

    public static int getTimestamp(byte[] header, int slot) {
        int off = SECTOR_BYTES + slot * 4;
        return ((header[off] & 0xFF) << 24)
                | ((header[off + 1] & 0xFF) << 16)
                | ((header[off + 2] & 0xFF) << 8)
                | (header[off + 3] & 0xFF);
    }

    public static int getSectorOffset(int location) {
        return location >>> 8;
    }

    public static int getSectorCount(int location) {
        return location & 0xFF;
    }

    public static BitSet getPresentSlots(byte[] header) {
        BitSet present = new BitSet(SLOT_COUNT);
        for (int i = 0; i < SLOT_COUNT; i++) {
            int loc = getLocation(header, i);
            if (getSectorOffset(loc) >= 2 && getSectorCount(loc) > 0) {
                present.set(i);
            }
        }
        return present;
    }

    /**
     * Returns slots whose location entry or timestamp entry changed between old and new headers.
     * If oldHeader is null, returns all populated slots in newHeader.
     */
    public static BitSet diffHeaderSlots(byte[] oldHeader, byte[] newHeader) {
        if (oldHeader == null || oldHeader.length != HEADER_BYTES) {
            return getPresentSlots(newHeader);
        }
        BitSet changed = new BitSet(SLOT_COUNT);
        for (int i = 0; i < SLOT_COUNT; i++) {
            int newLoc = getLocation(newHeader, i);
            int oldLoc = getLocation(oldHeader, i);
            int newTs = getTimestamp(newHeader, i);
            int oldTs = getTimestamp(oldHeader, i);
            if (newLoc != oldLoc || newTs != oldTs) {
                changed.set(i);
            }
        }
        return changed;
    }

    /**
     * Reads and decompresses selected slots from an .mca file (and companion .mcc files if external).
     * If slotsToRead is null, all populated slots are read.
     */
    public static ReadResult readChunks(Path mcaPath, BitSet slotsToRead) throws IOException {
        RegionCoords coords = parseRegionCoords(mcaPath);
        Path parentDir = mcaPath.getParent();
        Map<Integer, ChunkEntry> chunks = new HashMap<>();
        byte[] header = new byte[HEADER_BYTES];

        try (FileChannel ch = FileChannel.open(mcaPath, StandardOpenOption.READ)) {
            long fileSize = ch.size();
            if (fileSize < HEADER_BYTES) {
                return new ReadResult(header, new BitSet(SLOT_COUNT), chunks);
            }
            readFully(ch, 0, ByteBuffer.wrap(header));
            BitSet presentSlots = getPresentSlots(header);

            for (int slot = presentSlots.nextSetBit(0); slot >= 0; slot = presentSlots.nextSetBit(slot + 1)) {
                if (slotsToRead != null && !slotsToRead.get(slot)) {
                    continue;
                }
                int loc = getLocation(header, slot);
                int sectorOffset = getSectorOffset(loc);
                int sectorCount = getSectorCount(loc);
                int timestamp = getTimestamp(header, slot);

                long byteOffset = (long) sectorOffset * SECTOR_BYTES;
                if (byteOffset + 5 > fileSize) {
                    continue;
                }
                byte[] chunkHeader = new byte[5];
                readFully(ch, byteOffset, ByteBuffer.wrap(chunkHeader));
                int length = ((chunkHeader[0] & 0xFF) << 24)
                        | ((chunkHeader[1] & 0xFF) << 16)
                        | ((chunkHeader[2] & 0xFF) << 8)
                        | (chunkHeader[3] & 0xFF);
                byte codecByte = chunkHeader[4];
                int origCodec = AnvilCompression.stripExternalFlag(codecByte);

                byte[] compressed;
                if (AnvilCompression.isExternal(codecByte)) {
                    int cx = coords.chunkX(slot);
                    int cz = coords.chunkZ(slot);
                    Path extPath = parentDir.resolve("c." + cx + "." + cz + ".mcc");
                    if (!Files.exists(extPath)) {
                        throw new IOException("Missing external chunk file " + extPath + " referenced by " + mcaPath + " slot " + slot);
                    }
                    compressed = Files.readAllBytes(extPath);
                } else {
                    int payloadLen = length - 1;
                    if (payloadLen < 0 || byteOffset + 5 + payloadLen > fileSize
                            || payloadLen + 5 > sectorCount * SECTOR_BYTES) {
                        throw new IOException("Corrupt chunk header in " + mcaPath + " slot " + slot
                                + " (length=" + length + ", sectors=" + sectorCount + ", fileSize=" + fileSize + ")");
                    }
                    compressed = new byte[payloadLen];
                    readFully(ch, byteOffset + 5, ByteBuffer.wrap(compressed));
                }

                byte[] rawBytes = AnvilCompression.decompress(origCodec, compressed);
                chunks.put(slot, new ChunkEntry(slot, origCodec, timestamp, rawBytes));
            }
            return new ReadResult(header, presentSlots, chunks);
        }
    }

    private static void readFully(FileChannel ch, long position, ByteBuffer dst) throws IOException {
        long pos = position;
        while (dst.hasRemaining()) {
            int n = ch.read(dst, pos);
            if (n < 0) {
                throw new IOException("Unexpected EOF at offset " + pos);
            }
            pos += n;
        }
    }
}
