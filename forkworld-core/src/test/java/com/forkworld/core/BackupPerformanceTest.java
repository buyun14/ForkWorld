package com.forkworld.core;

import com.forkworld.core.anvil.*;
import com.forkworld.core.engine.*;
import com.forkworld.core.model.*;
import com.forkworld.core.scanner.DirtyHint;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class BackupPerformanceTest {
    @Test void logoutSurvivesBusyWorkerAndCoalesces() {
        var gate = new ExitBackup();
        UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();
        gate.left(alice);
        assertFalse(gate.ready(false,false));
        gate.left(bob);
        gate.left(bob);
        assertFalse(gate.ready(true,true));
        assertTrue(gate.pending());
        assertTrue(gate.ready(true,false));
        gate.consumed();
        assertFalse(gate.ready(true,false));
        assertEquals(Set.of(alice,bob), gate.takeDepartures());
        assertTrue(gate.takeDepartures().isEmpty());
    }

    private static AnvilRegionReader.ChunkEntry chunk(int slot, int size, int stamp) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return new AnvilRegionReader.ChunkEntry(slot, AnvilCompression.ZLIB, stamp, bytes);
    }

    @Test void reuseOnlyUnchangedTerrainAcrossSnapshots(@TempDir Path tmp) throws Exception {
        Path world = Files.createDirectory(tmp.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "test");
        Path region = world.resolve("dimensions/minecraft/overworld/region/r.0.0.mca");
        var options = BackupOptions.defaults("main", "test");
        var cache = new com.forkworld.core.render.SurfaceCache(Map.of(), 8192);
        String dim = "minecraft:overworld";
        try (var repo = ForkWorldRepository.open(tmp.resolve("db"))) {
            AnvilRegionWriter.writeRegion(region, Map.of(0, chunk(0, 30, 1), 1, chunk(1, 50, 1), 2, chunk(2, 30, 1)));
            repo.backup(world, options, null, null);
            var first = repo.readTileSurfaces("1", dim, 0, 0, cache);
            assertEquals(3, first.size());
            assertEquals(2L, cache.stats().get("misses"));
            AnvilRegionWriter.writeRegion(region, Map.of(0, chunk(0, 30, 1), 1, chunk(1, 75, 2)));
            repo.backup(world, options, null, null);
            var second = repo.readTileSurfaces("2", dim, 0, 0, cache);
            assertSame(first.get(0L), second.get(0L));
            assertEquals(2, second.size());
            assertEquals(1L, cache.stats().get("hits"));
            assertEquals(3L, cache.stats().get("misses"));
            repo.readTileSurfaces("2", dim, 0, 0, cache);
            assertEquals(3L, cache.stats().get("hits"));
        }
    }

    @Test void deltaAccountingMatchesFullBackupAndFallsBackForBulkChanges(@TempDir Path tmp) throws Exception {
        Path world = Files.createDirectory(tmp.resolve("world")), file = world.resolve("level.dat");
        Path region = world.resolve("dimensions/minecraft/overworld/region/r.0.0.mca");
        Path removed = region.resolveSibling("r.1.0.mca");
        Files.writeString(file,"base");
        AnvilRegionWriter.writeRegion(region,Map.of(0,chunk(0,200,1),1,chunk(1,320,1),2,chunk(2,80,1)));
        AnvilRegionWriter.writeRegion(removed,Map.of(0,chunk(0,30,1)));
        var opts = BackupOptions.defaults("main","test");
        try (var repo = ForkWorldRepository.open(tmp.resolve("db"))) {
            repo.backup(world,opts,null,null);
            Files.delete(removed);
            Files.writeString(file,"after");
            AnvilRegionWriter.writeRegion(region,Map.of(0,chunk(0,230,2),2,chunk(2,80,2),3,chunk(3,230,2)));
            var second = repo.backup(world,opts,null,null);
            var head = repo.resolveSnapshotInfo("main");
            assertEquals(545, head.logicalBytes());
            assertEquals(2, second.newBlobsStored());
            assertFalse(JsonParser.parseString(head.statsJson()).getAsJsonObject().get("blobIndexLoaded").getAsBoolean());
            var cold = repo.backup(world,new BackupOptions("main","manual","full",true,3,50),null,null);
            assertEquals(head.logicalBytes(),repo.resolveSnapshotInfo("main").logicalBytes());
            assertEquals(head.contentHash(),repo.resolveSnapshotInfo("main").contentHash());
            assertEquals(0,cold.newBlobsStored());
            Map<Integer, AnvilRegionReader.ChunkEntry> bulk = new HashMap<>();
            long expected = 5;
            for (int i=0;i<160;i++) {
                bulk.put(i,chunk(i,500+i,3));
                expected += 500+i;
            }
            AnvilRegionWriter.writeRegion(region,bulk);
            repo.backup(world,opts,null,null);
            var large = repo.resolveSnapshotInfo("main");
            assertEquals(expected,large.logicalBytes());
            assertTrue(JsonParser.parseString(large.statsJson()).getAsJsonObject().get("blobIndexLoaded").getAsBoolean());
            repo.backup(world,opts,new DirtyHint(false,Map.of(),Map.of("level.dat", "live".getBytes())),null);
            assertEquals(expected-1,repo.resolveSnapshotInfo("main").logicalBytes());
            assertTrue(repo.verify(null).ok());
        }
    }

    @Test void tileResolvesLegacyAndModernPathsAcrossDeletion(@TempDir Path tmp) throws Exception {
        Path world = Files.createDirectory(tmp.resolve("world"));
        Files.writeString(world.resolve("level.dat"),"test");
        Path legacy = world.resolve("DIM-1/region/r.-1.0.mca");
        Path modern = world.resolve("dimensions/test/moon/region/r.0.0.mca");
        AnvilRegionWriter.writeRegion(legacy,Map.of(31,chunk(31,23,1)));
        AnvilRegionWriter.writeRegion(modern,Map.of(0,chunk(0,90,1),16,chunk(16,60,1)));
        var opts = BackupOptions.defaults("main","test");
        try (var repo = ForkWorldRepository.open(tmp.resolve("repo.db"))) {
            repo.backup(world,opts,null,null);
            AnvilRegionWriter.writeRegion(modern,Map.of(16,chunk(16,60,1)));
            repo.backup(world,opts,null,null);
            assertEquals(1,repo.readTileChunkNbts("2","minecraft:the_nether",-1,0).size());
            assertTrue(repo.readTileChunkNbts("2","test:moon",0,0).isEmpty());
            assertEquals(1,repo.readTileChunkNbts("2","test:moon",1,0).size());
            assertEquals(ChunkDiffEntry.DiffStatus.DELETED,repo.tileChanges("1","2","test:moon",0,0).get(0L));
        }
    }

    @Test void pruneYieldsAndProtectsOtherBranchHeadsAndTags(@TempDir Path tmp) throws Exception {
        Path world = Files.createDirectory(tmp.resolve("world"));
        try (var repo = ForkWorldRepository.open(tmp.resolve("repo.db"))) {
            for (int i=1; i<=7; i++) {
                Files.writeString(world.resolve("level.dat"), "x".repeat(i));
                repo.backup(world,BackupOptions.defaults("main","test"),null,null);
            }
            repo.createBranch("pinned","2","test");
            repo.createTag("protected","3","");
            var keep = new RetentionPolicy(1,0,0,0);
            var calls = new AtomicInteger();
            assertEquals(1,repo.pruneBatch("main",keep,0,6,()->calls.incrementAndGet()<=2));
            assertEquals(2,repo.pruneBatch("main",keep,0,2,()->true));
            assertEquals(1,repo.pruneBatch("main",keep,1,8,()->true));
            assertEquals(2,repo.resolveSnapshotInfo("pinned").id());
            assertEquals(3,repo.resolveSnapshotInfo("3").id());
            assertEquals(7,repo.resolveSnapshotInfo("main").id());
            repo.restore("main",tmp.resolve("out"),null);
            assertEquals("xxxxxxx",Files.readString(tmp.resolve("out/level.dat")));
            assertTrue(repo.verify(null).ok());
        }
    }
}
