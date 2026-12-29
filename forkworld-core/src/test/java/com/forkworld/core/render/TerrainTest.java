package com.forkworld.core.render;

import com.forkworld.core.anvil.AnvilCompression;
import com.forkworld.core.anvil.AnvilRegionReader;
import com.forkworld.core.anvil.AnvilRegionWriter;
import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.BackupOptions;
import com.forkworld.core.model.ByteArrayKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.Map;
import javax.imageio.ImageIO;
import static org.junit.jupiter.api.Assertions.*;

class TerrainTest {
    private static byte[] chunk(String upper, String biome) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeByte(10); out.writeUTF("");
        out.writeByte(3); out.writeUTF("yPos"); out.writeInt(0);
        out.writeByte(10); out.writeUTF("Heightmaps");
        for (String name : new String[]{"WORLD_SURFACE", "OCEAN_FLOOR"}) {
            out.writeByte(12); out.writeUTF(name); out.writeInt(32);
            for (int i = 0; i < 32; i++) out.writeLong(name.startsWith("WORLD") ? 0x2020202020202020L : 0x1010101010101010L);
        }
        out.writeByte(0);
        out.writeByte(9); out.writeUTF("sections"); out.writeByte(10); out.writeInt(2);
        for (int i = 0; i < 2; i++) {
            out.writeByte(1); out.writeUTF("Y"); out.writeByte(i);
            for (String key : new String[]{"biomes", "block_states"}) {
                out.writeByte(10); out.writeUTF(key);
                out.writeByte(9); out.writeUTF("palette"); out.writeByte(8); out.writeInt(1);
                out.writeUTF(key.equals("biomes") ? biome : i == 0 ? "minecraft:sand" : upper);
                out.writeByte(0);
            }
            out.writeByte(0);
        }
        out.writeByte(0);
        return bytes.toByteArray();
    }

    @Test void waterTintBedAndCeiling() throws Exception {
        byte[] raw = chunk("minecraft:water", "minecraft:swamp");
        var parsed = MinimalNbtReader.parseChunk(raw);
        assertEquals("minecraft:swamp", parsed.sections().getLast().biome(15, 15, 15));
        assertEquals(16, ChunkTopDownRenderer.getHeightmapValue(parsed.oceanFloor(), 255, 8));
        var plain = ChunkTopDownRenderer.surface(raw, false, Map.of(), null, false, false);
        var tinted = ChunkTopDownRenderer.surface(raw, false, Map.of(), null, true, false);
        var deep = ChunkTopDownRenderer.surface(raw, false, Map.of(), null, true, true);
        var shallow = ChunkTopDownRenderer.surface(raw, false, Map.of(), 16, true, true);
        var sand = ChunkTopDownRenderer.surface(raw, true, Map.of(), 10, true, true);
        assertEquals(31, deep.heights256()[0]);
        assertEquals(10, sand.heights256()[0]);
        assertEquals(BlockColorPalette.colorOf("minecraft:sand"), sand.rgb256()[0]);
        assertNotEquals(plain.rgb256()[0], tinted.rgb256()[0]);
        assertNotEquals(deep.rgb256()[0], tinted.rgb256()[0]);
        assertNotEquals(deep.rgb256()[0], shallow.rgb256()[0]);
        assertEquals(0x7f7f7f, TerrainPyramid.halve(new int[]{0xff0000,0xff00,0xff,0xffffff},2)[0]);
    }

    @Test void diskRestartAndIsolation(@TempDir Path tmp) throws Exception {
        Path db = tmp.resolve("derived.db");
        byte[] raw = chunk("minecraft:water", "minecraft:swamp");
        var hash = new ByteArrayKey(new byte[32]);
        int[] expected;
        try (var disk = new TerrainDisk(db, 2)) {
            var cache = new SurfaceCache(Map.of(), 0, disk, true, true);
            expected = cache.render(hash, false, null, raw).rgb256();
        }
        try (var disk = new TerrainDisk(db, 2)) {
            var cache = new SurfaceCache(Map.of(), 0, disk, true, true);
            assertArrayEquals(expected, cache.lookup(hash, false, null).rgb256());
            assertNull(cache.lookup(hash, true, null));
            assertNull(cache.lookup(hash, false, 64));
            var other = hash.bytes(); other[31] = 1;
            assertNull(cache.lookup(new ByteArrayKey(other), false, null));
            assertNull(new SurfaceCache(Map.of("other", 1), 0, disk, true, true).lookup(hash, false, null));
            assertNull(new SurfaceCache(Map.of(), 0, disk, true, false).lookup(hash, false, null));
        }
        Files.delete(db);
        try (var disk = new TerrainDisk(db, 0)) { assertFalse(disk.enabled()); }
        assertFalse(Files.exists(db));
    }

    private static AnvilRegionReader.ChunkEntry entry(int slot, byte[] data) {
        return new AnvilRegionReader.ChunkEntry(slot, AnvilCompression.ZLIB, 1, data);
    }

    @Test void bordersAndProgressivePyramid(@TempDir Path tmp) throws Exception {
        Path world = Files.createDirectory(tmp.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "test");
        Path region = world.resolve("dimensions/minecraft/overworld/region");
        var rock = chunk("minecraft:stone", "minecraft:plains");
        AnvilRegionWriter.writeRegion(region.resolve("r.0.0.mca"), Map.of(0, entry(0, rock)));
        AnvilRegionWriter.writeRegion(region.resolve("r.-1.0.mca"), Map.of(31, entry(31, rock)));
        AnvilRegionWriter.writeRegion(region.resolve("r.0.-1.mca"), Map.of(992, entry(992, rock)));
        String dim = "minecraft:overworld";
        try (var repo = ForkWorldRepository.open(tmp.resolve("db")); var disk = new TerrainDisk(tmp.resolve("derived.db"), 2)) {
            var opts = BackupOptions.defaults("main", "test");
            repo.backup(world, opts, null, null);
            var hashes = repo.terrainHashes(1, dim, 0, 0, true);
            assertEquals(3, hashes.size());
            assertTrue(hashes.containsKey(ChunkTopDownRenderer.packKey(-1, 0)));
            assertTrue(hashes.containsKey(ChunkTopDownRenderer.packKey(0, -1)));
            var cache = new SurfaceCache(Map.of(), 0, disk, true, true);
            var tile = new TerrainPyramid(1, dim, 0, 0, 1, null);
            assertFalse(tile.advance(repo, cache, null, 0));
            assertTrue(tile.advance(repo, cache, null, Long.MAX_VALUE));
            var image = ImageIO.read(new ByteArrayInputStream(tile.png()));
            assertEquals(BlockColorPalette.colorOf("minecraft:stone"), image.getRGB(0,0) & 0xffffff);
            assertEquals(0x10151d, image.getRGB(255,255) & 0xffffff);
            long hits = disk.hits();
            TerrainPyramid.leaf(repo, cache, 1, dim, 0, 0, null, true, null);
            assertEquals(hits + 1, disk.hits());
            AnvilRegionWriter.writeRegion(region.resolve("r.-1.0.mca"), Map.of(31, new AnvilRegionReader.ChunkEntry(31, AnvilCompression.ZLIB, 2, new byte[8])));
            repo.backup(world, opts, null, null);
            assertTrue(repo.changedTerrainTiles(2).contains(new ForkWorldRepository.TerrainTile(dim, 0, 0)));
            var modified = TerrainPyramid.leaf(repo, cache, 2, dim, 0, 0, null, true, null);
            assertNotEquals(image.getRGB(0,0) & 0xffffff, modified[0]);
        }
    }

    @Test void queuedWritesDoNotWaitForDatabaseLock(@TempDir Path tmp) throws Exception {
        Path path = tmp.resolve("lock.db");
        byte[] payload = new byte[1536];
        try (var disk = new TerrainDisk(path, 4);
             var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path.toUri().toASCIIString());
             var sql = connection.createStatement()) {
            try (var rs = sql.executeQuery("PRAGMA journal_mode")) {
                assertTrue(rs.next());
                assertEquals("wal", rs.getString(1));
            }
            sql.execute("BEGIN IMMEDIATE");
            try {
                for (int i = 0; i < 600; i++) disk.put("surface" + i, payload);
                assertArrayEquals(payload, disk.get("surface0", payload.length));
                assertEquals(600, disk.queued());
                assertEquals(0, disk.writes());
                assertEquals(0, disk.drops());
            } finally {
                sql.execute("ROLLBACK");
            }
        }
        try (var disk = new TerrainDisk(path, 4)) {
            assertArrayEquals(payload, disk.get("surface0", payload.length));
            assertArrayEquals(payload, disk.get("surface599", payload.length));
        }
    }

    @Test void resumeInsideLeafWithoutCachingPartialPixels(@TempDir Path tmp) throws Exception {
        Path world = Files.createDirectory(tmp.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "test");
        var chunks = new java.util.HashMap<Integer, AnvilRegionReader.ChunkEntry>();
        for (int i = 0; i < 96; i++) {
            int slot = (i / 16) * 32 + i % 16;
            chunks.put(slot, entry(slot, chunk("test:block_" + i, "minecraft:forest")));
        }
        AnvilRegionWriter.writeRegion(world.resolve("region/r.0.0.mca"), chunks);
        try (var repo = ForkWorldRepository.open(tmp.resolve("db")); var disk = new TerrainDisk(tmp.resolve("derived.db"), 4)) {
            repo.backup(world, BackupOptions.defaults("main", "test"), null, null);
            var cache = new SurfaceCache(Map.of(), 0, disk, true, true);
            var tile = new TerrainPyramid(1, "minecraft:overworld", 0, 0, 1, null);
            assertFalse(tile.advance(repo, cache, null, 0));
            assertEquals(32L, cache.stats().get("misses"));
            assertTrue(disk.writes() <= 32 && disk.queued() <= 32);
            assertFalse(tile.advance(repo, cache, null, 0));
            assertEquals(64L, cache.stats().get("misses"));
            assertTrue(tile.advance(repo, cache, null, Long.MAX_VALUE));
            assertEquals(96L, cache.stats().get("misses"));
            var reference = new TerrainPyramid(1, "minecraft:overworld", 0, 0, 1, null);
            assertTrue(reference.advance(repo, new SurfaceCache(Map.of(), 0), null, Long.MAX_VALUE));
            assertArrayEquals(reference.png(), tile.png());
        }
    }
}
