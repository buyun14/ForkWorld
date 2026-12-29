package com.forkworld.core.anvil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reconstructs valid, 4KB sector-aligned Anvil region files (.mca) and companion
 * external chunk files (c.x.z.mcc) from decompressed ChunkEntry records.
 */
public final class AnvilRegionWriter {
    private static final int SECTOR_BYTES = AnvilRegionReader.SECTOR_BYTES;
    private static final int HEADER_BYTES = AnvilRegionReader.HEADER_BYTES;
    private static final int MAX_INLINE_BYTES = 255 * SECTOR_BYTES;

    private AnvilRegionWriter() {
    }

    public static void writeRegion(Path mcaPath, Map<Integer, AnvilRegionReader.ChunkEntry> chunks) throws IOException {
        Path parentDir = mcaPath.getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }
        if (chunks.isEmpty()) {
            return;
        }
        AnvilRegionReader.RegionCoords coords = AnvilRegionReader.parseRegionCoords(mcaPath);

        byte[] header = new byte[HEADER_BYTES];
        TreeMap<Integer, AnvilRegionReader.ChunkEntry> sorted = new TreeMap<>(chunks);
        Path tmpMca = mcaPath.resolveSibling(mcaPath.getFileName().toString() + ".tmp");

        try (FileChannel ch = FileChannel.open(tmpMca,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            // Reserve 8KB header
            ch.write(ByteBuffer.allocate(HEADER_BYTES), 0);

            int currentSector = 2;
            byte[] zeros = new byte[SECTOR_BYTES];

            for (AnvilRegionReader.ChunkEntry entry : sorted.values()) {
                int slot = entry.slotIndex();
                if (slot < 0 || slot >= AnvilRegionReader.SLOT_COUNT) {
                    throw new IllegalArgumentException("Invalid slot index: " + slot);
                }
                int codec = entry.origCodec();
                byte[] compressed = AnvilCompression.compress(codec, entry.rawBytes());
                int recordLen = 5 + compressed.length;
                int sectorCount;

                if (recordLen > MAX_INLINE_BYTES) {
                    // External .mcc chunk file
                    int cx = coords.chunkX(slot);
                    int cz = coords.chunkZ(slot);
                    Path extPath = parentDir.resolve("c." + cx + "." + cz + ".mcc");
                    writeAtomic(extPath, compressed);

                    sectorCount = 1;
                    ByteBuffer stub = ByteBuffer.allocate(SECTOR_BYTES);
                    stub.putInt(1); // length = 1 (codec byte only)
                    stub.put((byte) (codec | AnvilCompression.EXTERNAL_FLAG));
                    stub.position(SECTOR_BYTES).flip();
                    writeFully(ch, (long) currentSector * SECTOR_BYTES, stub);
                } else {
                    sectorCount = (recordLen + SECTOR_BYTES - 1) / SECTOR_BYTES;
                    int paddedLen = sectorCount * SECTOR_BYTES;
                    ByteBuffer payload = ByteBuffer.allocate(paddedLen);
                    payload.putInt(compressed.length + 1);
                    payload.put((byte) codec);
                    payload.put(compressed);
                    int remaining = paddedLen - recordLen;
                    if (remaining > 0) {
                        payload.put(zeros, 0, remaining);
                    }
                    payload.flip();
                    writeFully(ch, (long) currentSector * SECTOR_BYTES, payload);
                }

                int location = (currentSector << 8) | (sectorCount & 0xFF);
                writeIntBE(header, slot * 4, location);
                writeIntBE(header, SECTOR_BYTES + slot * 4, entry.timestamp());
                currentSector += sectorCount;
            }

            // Write header at start of file
            writeFully(ch, 0, ByteBuffer.wrap(header));
            ch.force(true);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tmpMca);
            throw e;
        }

        moveAtomic(tmpMca, mcaPath);
    }

    private static void writeIntBE(byte[] buf, int off, int value) {
        buf[off] = (byte) (value >>> 24);
        buf[off + 1] = (byte) (value >>> 16);
        buf[off + 2] = (byte) (value >>> 8);
        buf[off + 3] = (byte) value;
    }

    private static void writeFully(FileChannel ch, long position, ByteBuffer src) throws IOException {
        long pos = position;
        while (src.hasRemaining()) {
            pos += ch.write(src, pos);
        }
    }

    private static void writeAtomic(Path target, byte[] data) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        Files.write(tmp, data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        moveAtomic(tmp, target);
    }

    private static void moveAtomic(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
