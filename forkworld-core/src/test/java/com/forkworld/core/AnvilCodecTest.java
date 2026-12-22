package com.forkworld.core;

import com.forkworld.core.anvil.AnvilCompression;
import com.forkworld.core.anvil.AnvilRegionReader;
import com.forkworld.core.anvil.AnvilRegionWriter;
import com.forkworld.core.storage.SqliteBlobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class AnvilCodecTest {

    @Test
    void roundTripAllVanillaCodecs(@TempDir Path tmp) throws Exception {
        Path mca = tmp.resolve("r.0.0.mca");
        Random rng = new Random(42);
        Map<Integer, AnvilRegionReader.ChunkEntry> input = new HashMap<>();

        int[] codecs = {AnvilCompression.GZIP, AnvilCompression.ZLIB, AnvilCompression.NONE, AnvilCompression.LZ4};
        for (int i = 0; i < codecs.length; i++) {
            byte[] payload = makeSamplePayload(rng, 4096 + i * 1024);
            input.put(i, new AnvilRegionReader.ChunkEntry(i, codecs[i], 1000 + i, payload));
        }

        AnvilRegionWriter.writeRegion(mca, input);
        assertTrue(Files.exists(mca));
        assertEquals(0, Files.size(mca) % 4096, "MCA must be 4KB sector-aligned");

        AnvilRegionReader.ReadResult rr = AnvilRegionReader.readChunks(mca, null);
        assertEquals(codecs.length, rr.chunks().size());
        for (int i = 0; i < codecs.length; i++) {
            AnvilRegionReader.ChunkEntry actual = rr.chunks().get(i);
            assertNotNull(actual);
            assertEquals(codecs[i], actual.origCodec());
            assertEquals(1000 + i, actual.timestamp());
            assertArrayEquals(input.get(i).rawBytes(), actual.rawBytes());
        }
    }

    @Test
    void roundTripExternalMccChunk(@TempDir Path tmp) throws Exception {
        Path mca = tmp.resolve("r.-1.2.mca");
        // High-entropy payload > 1 MiB forces external .mcc storage even after Zlib
        Random rng = new Random(12345);
        byte[] huge = new byte[1_200_000];
        rng.nextBytes(huge);

        Map<Integer, AnvilRegionReader.ChunkEntry> input = Map.of(
                5, new AnvilRegionReader.ChunkEntry(5, AnvilCompression.ZLIB, 7777, huge)
        );
        AnvilRegionWriter.writeRegion(mca, input);

        // Slot 5 in r.-1.2.mca => chunkX = -32 + 5 = -27, chunkZ = 64 + 0 = 64
        Path mcc = tmp.resolve("c.-27.64.mcc");
        assertTrue(Files.exists(mcc), "Oversized chunk must spill into companion .mcc file");

        AnvilRegionReader.ReadResult rr = AnvilRegionReader.readChunks(mca, null);
        assertEquals(1, rr.chunks().size());
        AnvilRegionReader.ChunkEntry actual = rr.chunks().get(5);
        assertEquals(AnvilCompression.ZLIB, actual.origCodec());
        assertEquals(7777, actual.timestamp());
        assertArrayEquals(huge, actual.rawBytes());
    }

    @Test
    void sectorRelocationAndTimestampChangeKeepIdenticalHash(@TempDir Path tmp) throws Exception {
        byte[] chunkA = makeSamplePayload(new Random(1), 6000);
        byte[] chunkB = makeSamplePayload(new Random(2), 5000);

        Path mca1 = tmp.resolve("a/r.0.0.mca");
        Map<Integer, AnvilRegionReader.ChunkEntry> m1 = new HashMap<>();
        m1.put(0, new AnvilRegionReader.ChunkEntry(0, AnvilCompression.ZLIB, 100, chunkA));
        m1.put(1, new AnvilRegionReader.ChunkEntry(1, AnvilCompression.ZLIB, 100, chunkB));
        AnvilRegionWriter.writeRegion(mca1, m1);

        // Change sector ordering (add a new chunk at slot 0 shift by changing chunkB size? write chunkA at slot 32)
        // and mutate timestamp while keeping raw chunk bytes identical
        Path mca2 = tmp.resolve("b/r.0.0.mca");
        Map<Integer, AnvilRegionReader.ChunkEntry> m2 = new HashMap<>();
        m2.put(0, new AnvilRegionReader.ChunkEntry(0, AnvilCompression.ZLIB, 999999, chunkA));
        m2.put(1, new AnvilRegionReader.ChunkEntry(1, AnvilCompression.ZLIB, 888888, chunkB));
        m2.put(2, new AnvilRegionReader.ChunkEntry(2, AnvilCompression.ZLIB, 777777, chunkA));
        AnvilRegionWriter.writeRegion(mca2, m2);

        var r1 = AnvilRegionReader.readChunks(mca1, null);
        var r2 = AnvilRegionReader.readChunks(mca2, null);
        assertEquals(SqliteBlobStore.sha256(r1.chunks().get(0).rawBytes()),
                SqliteBlobStore.sha256(r2.chunks().get(0).rawBytes()));
        assertEquals(SqliteBlobStore.sha256(r1.chunks().get(0).rawBytes()),
                SqliteBlobStore.sha256(r2.chunks().get(2).rawBytes()));
    }

    private static byte[] makeSamplePayload(Random rng, int size) {
        byte[] out = new byte[size];
        // Mix repetitive Minecraft-like bytes with random bytes
        for (int i = 0; i < size; i++) {
            out[i] = (i % 4 == 0) ? (byte) rng.nextInt(16) : (byte) ('a' + (i % 26));
        }
        return out;
    }
}
