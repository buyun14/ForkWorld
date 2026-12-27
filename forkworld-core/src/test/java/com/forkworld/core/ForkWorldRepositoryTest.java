package com.forkworld.core;

import com.forkworld.core.anvil.AnvilCompression;
import com.forkworld.core.anvil.AnvilRegionReader;
import com.forkworld.core.anvil.AnvilRegionWriter;
import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.BackupOptions;
import com.forkworld.core.model.BackupResult;
import com.forkworld.core.model.DiffResult;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.model.GcStats;
import com.forkworld.core.model.RestoreResult;
import com.forkworld.core.model.RetentionPolicy;
import com.forkworld.core.model.VerifyReport;
import com.forkworld.core.scanner.DirtyHint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class ForkWorldRepositoryTest {

    @Test
    void fullLifecycleBackupIncrementalBranchDiffRestoreVerifyDeleteGc(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world");
        Path repoDb = tmp.resolve("repo/repository.db");
        Random rng = new Random(99);

        // Build an MC 26.3 layout world
        byte[] chunk0 = randomBytes(rng, 8192);
        byte[] chunk1 = randomBytes(rng, 8192);
        byte[] chunk2 = randomBytes(rng, 8192);
        byte[] chunk0v2 = randomBytes(rng, 8192);
        byte[] chunk3 = randomBytes(rng, 8192);

        Path overworldR00 = world.resolve("dimensions/minecraft/overworld/region/r.0.0.mca");
        Path netherR00 = world.resolve("dimensions/minecraft/the_nether/region/r.0.0.mca");
        Map<Integer, AnvilRegionReader.ChunkEntry> ow1 = new HashMap<>();
        ow1.put(0, new AnvilRegionReader.ChunkEntry(0, AnvilCompression.ZLIB, 100, chunk0));
        ow1.put(1, new AnvilRegionReader.ChunkEntry(1, AnvilCompression.ZLIB, 100, chunk1));
        AnvilRegionWriter.writeRegion(overworldR00, ow1);
        AnvilRegionWriter.writeRegion(netherR00, Map.of(
                0, new AnvilRegionReader.ChunkEntry(0, AnvilCompression.LZ4, 200, chunk2)
        ));

        writeFile(world.resolve("level.dat"), "LEVEL_V1");
        writeFile(world.resolve("players/data/abc.dat"), "PLAYER_V1");
        writeFile(world.resolve("streamsreflowing/lattice.pin"), "CUSTOM_MOD_DATA_V1");
        writeFile(world.resolve("session.lock"), "SHOULD_BE_IGNORED");

        EnvironmentManifest env1 = new EnvironmentManifest("26.3", "neoforge", "26.3.0.119",
                Map.of("mekanism", "10.8.0", "c2me", "0.4.2"));
        EnvironmentManifest env2 = new EnvironmentManifest("26.3", "neoforge", "26.3.0.119",
                Map.of("mekanism", "10.9.0", "newmod", "1.0.0"));

        try (ForkWorldRepository repo = ForkWorldRepository.open(repoDb)) {
            // 1. Baseline backup
            BackupResult s1 = repo.backup(world, BackupOptions.defaults("main", "initial"), DirtyHint.empty(), env1);
            assertEquals(1, s1.snapshotId());
            assertTrue(s1.isCheckpoint());
            assertEquals(3, s1.changedChunks());
            assertEquals(3, s1.changedRegularFiles()); // session.lock ignored

            // 2. Touch timestamp only on chunk1 (same payload) + modify chunk0 + add chunk3 + remove player file
            Map<Integer, AnvilRegionReader.ChunkEntry> ow2 = new HashMap<>();
            ow2.put(0, new AnvilRegionReader.ChunkEntry(0, AnvilCompression.ZLIB, 500, chunk0v2));
            ow2.put(1, new AnvilRegionReader.ChunkEntry(1, AnvilCompression.ZLIB, 500, chunk1)); // same bytes, new ts
            ow2.put(3, new AnvilRegionReader.ChunkEntry(3, AnvilCompression.ZLIB, 500, chunk3));
            AnvilRegionWriter.writeRegion(overworldR00, ow2);
            writeFile(world.resolve("players/data/abc.dat"), "PLAYER_V2");

            BitSet dirtyOw = new BitSet();
            dirtyOw.set(0);
            dirtyOw.set(1);
            dirtyOw.set(3);
            DirtyHint hint = new DirtyHint(false,
                    Map.of("dimensions/minecraft/overworld/region/r.0.0.mca", dirtyOw),
                    Map.of("level.dat", "LEVEL_V1_PRECAPTURED".getBytes(StandardCharsets.UTF_8)));

            BackupResult s2 = repo.backup(world, BackupOptions.defaults("main", "second"), hint, env2);
            assertEquals(2, s2.snapshotId());
            assertFalse(s2.isCheckpoint());
            assertEquals(1, s2.skippedMcaFiles(), "Nether MCA should have been skipped completely");
            assertEquals(2, s2.changedChunks(), "Only chunk0v2 and chunk3 changed content");
            assertEquals(1, s2.dedupedChunks(), "chunk1 timestamp change must deduplicate");
            assertEquals(2, s2.changedRegularFiles(), "player file + pre-captured level.dat");

            // 3. Branch creation and diff
            repo.createBranch("exp", "1", "experiment");
            DiffResult diff = repo.diff("1", "2");
            assertEquals(1, diff.chunkDiffsByDimension().get("minecraft:overworld").added());
            assertEquals(1, diff.chunkDiffsByDimension().get("minecraft:overworld").modified());
            assertTrue(diff.envDiff().hasDifferences());
            assertTrue(diff.envDiff().missingMods().contains("c2me@0.4.2"));
            assertTrue(diff.envDiff().addedMods().contains("newmod@1.0.0"));
            assertEquals(1, diff.envDiff().changedVersions().size());

            // 4. Restore snapshot 1 and verify byte-for-byte
            Path out1 = tmp.resolve("restore1");
            RestoreResult r1 = repo.restore("1", out1, env2);
            assertTrue(r1.envDiff().hasDifferences());
            assertEquals("LEVEL_V1", Files.readString(out1.resolve("level.dat")));
            assertEquals("PLAYER_V1", Files.readString(out1.resolve("players/data/abc.dat")));
            assertEquals("CUSTOM_MOD_DATA_V1", Files.readString(out1.resolve("streamsreflowing/lattice.pin")));
            assertFalse(Files.exists(out1.resolve("session.lock")));
            var restOw1 = AnvilRegionReader.readChunks(out1.resolve("dimensions/minecraft/overworld/region/r.0.0.mca"), null);
            assertEquals(2, restOw1.chunks().size());
            assertArrayEquals(chunk0, restOw1.chunks().get(0).rawBytes());
            assertArrayEquals(chunk1, restOw1.chunks().get(1).rawBytes());

            // 5. Verify integrity OK
            VerifyReport okReport = repo.verify(null);
            assertTrue(okReport.ok());

            // 6. Safely delete parent snapshot #1 — child #2 MUST still restore cleanly!
            repo.deleteSnapshot("1");
            GcStats gc = repo.gc(true);
            assertTrue(gc.deletedBlobs() >= 2, "chunk0 and PLAYER_V1 blobs should be reclaimed");

            Path out2 = tmp.resolve("restore2");
            repo.restore("2", out2, null);
            assertEquals("LEVEL_V1_PRECAPTURED", Files.readString(out2.resolve("level.dat")));
            assertEquals("PLAYER_V2", Files.readString(out2.resolve("players/data/abc.dat")));
            var restOw2 = AnvilRegionReader.readChunks(out2.resolve("dimensions/minecraft/overworld/region/r.0.0.mca"), null);
            assertEquals(3, restOw2.chunks().size());
            assertArrayEquals(chunk0v2, restOw2.chunks().get(0).rawBytes());
            assertArrayEquals(chunk1, restOw2.chunks().get(1).rawBytes());
            assertEquals(500, restOw2.chunks().get(1).timestamp());
            assertArrayEquals(chunk3, restOw2.chunks().get(3).rawBytes());

            assertTrue(repo.verify(null).ok());
        }
    }

    @Test
    void verifyDetectsCorruptedBlobAndCrashRecoveryCleansPending(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world");
        Path repoDb = tmp.resolve("repo.db");
        writeFile(world.resolve("level.dat"), "HELLO_WORLD_BACKUP_DATA_1234567890");

        try (ForkWorldRepository repo = ForkWorldRepository.open(repoDb)) {
            repo.backup(world, BackupOptions.defaults("main", "ok"), DirtyHint.empty(), EnvironmentManifest.unknown());
        }

        // Simulate crash leaving a PENDING snapshot AND corrupt one blob byte
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + repoDb);
             Statement st = c.createStatement()) {
            st.execute("""
                    INSERT INTO snapshots(uuid, parent_id, branch, created_at, trigger_reason, message, status, is_checkpoint)
                    VALUES ('pending-crash-uuid', 1, 'main', 12345, 'manual', 'crashed', 'PENDING', 0)
                    """);
            st.execute("UPDATE blobs SET data = zeroblob(length(data)) WHERE rowid = (SELECT rowid FROM blobs LIMIT 1)");
        } catch (Exception e) {
            // WITHOUT ROWID tables don't have rowid — corrupt via subquery on hash
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + repoDb);
                 Statement st = c.createStatement()) {
                st.execute("""
                        INSERT OR IGNORE INTO snapshots(uuid, parent_id, branch, created_at, trigger_reason, message, status, is_checkpoint)
                        VALUES ('pending-crash-uuid', 1, 'main', 12345, 'manual', 'crashed', 'PENDING', 0)
                        """);
                st.execute("UPDATE blobs SET data = X'DEADBEEF' WHERE hash = (SELECT hash FROM blobs LIMIT 1)");
            }
        }

        // Reopen triggers crash recovery
        try (ForkWorldRepository repo = ForkWorldRepository.open(repoDb)) {
            assertEquals(1, repo.listSnapshots(null, 10).size(), "PENDING snapshot must be cleaned up");
            VerifyReport rep = repo.verify(null);
            assertFalse(rep.ok(), "Verify must catch corrupted blob");
            assertEquals(1, rep.corruptBlobs());
        }
    }

    private static AnvilRegionReader.ChunkEntry chunk(int slot, int stamp) {
        return new AnvilRegionReader.ChunkEntry(slot, AnvilCompression.ZLIB, stamp, new byte[]{(byte) stamp});
    }

    @Test
    void pruneDeltaPreservesForksTombstonesAndCachedHead(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world");
        Path db = tmp.resolve("repository.db");
        String path = "dimensions/minecraft/overworld/region/r.0.0.mca";
        Path region = world.resolve(path);
        var main = BackupOptions.defaults("main", "");
        try (var repo = ForkWorldRepository.open(db)) {
            writeFile(world.resolve("old.dat"), "base");
            AnvilRegionWriter.writeRegion(region, Map.of(0, chunk(0, 10), 1, chunk(1, 10), 2, chunk(2, 10)));
            repo.backup(world, main, null, null);
            repo.createTag("baseline", "1", "");
            Files.delete(world.resolve("old.dat"));
            writeFile(world.resolve("new.dat"), "middle");
            writeFile(world.resolve("only-middle.dat"), "orphan");
            AnvilRegionWriter.writeRegion(region, Map.of(1, chunk(1, 20), 2, chunk(2, 10)));
            repo.backup(world, main, null, null);
            repo.createBranch("fork", "2", "");
            Files.delete(world.resolve("only-middle.dat"));
            repo.backup(world, BackupOptions.defaults("fork", ""), null, null);
            writeFile(world.resolve("new.dat"), "newest!");
            AnvilRegionWriter.writeRegion(region, Map.of(1, chunk(1, 30), 2, chunk(2, 10), 3, chunk(3, 30)));
            repo.backup(world, main, null, null);
            assertEquals(1, repo.pruneWithPolicy("main", new RetentionPolicy(1, 0, 0, 0)));
            assertEquals(1, repo.gcAfterPrune(false).deletedBlobs());
        }
        try (var repo = ForkWorldRepository.open(db)) {
            for (String branch : new String[]{"main", "fork"}) {
                boolean fork = branch.equals("fork");
                var head = repo.resolveSnapshotInfo(branch);
                assertEquals(1L, head.parentId());
                assertFalse(head.isCheckpoint());
                Path out = tmp.resolve(branch);
                repo.restore(branch, out, null);
                assertFalse(Files.exists(out.resolve("old.dat")));
                assertFalse(Files.exists(out.resolve("only-middle.dat")));
                assertEquals(fork ? "middle" : "newest!", Files.readString(out.resolve("new.dat")));
                var chunks = AnvilRegionReader.readChunks(out.resolve(path), null).chunks();
                assertFalse(chunks.containsKey(0));
                assertEquals(fork ? 20 : 30, chunks.get(1).timestamp());
                assertEquals(10, chunks.get(2).timestamp());
                assertEquals(!fork, chunks.containsKey(3));
            }
            var result = repo.backup(world, main, null, null);
            assertEquals(1, result.skippedMcaFiles());
            assertEquals(1, result.skippedRegularFiles());
            assertEquals(0, result.readChunks());
            assertTrue(repo.verify(null).ok());
        }
    }

    @Test
    void checkpointsAreIndependentAndRewindingHeadInvalidatesCache(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world"), db = tmp.resolve("repository.db");
        var main = BackupOptions.defaults("main", "");
        try (var repo = ForkWorldRepository.open(db)) {
            writeFile(world.resolve("a.dat"), "a");
            repo.backup(world, main, null, null);
            writeFile(world.resolve("b.dat"), "b");
            repo.backup(world, main, null, null);
            Files.delete(world.resolve("b.dat"));
            repo.backup(world, new BackupOptions("main", "manual", "", false, 3, 1), null, null);
            repo.deleteSnapshot("2");
            repo.restore("3", tmp.resolve("out"), null);
            assertFalse(Files.exists(tmp.resolve("out/b.dat")));
            assertTrue(repo.resolveSnapshotInfo("3").isCheckpoint());
            assertEquals(1L, repo.resolveSnapshotInfo("3").parentId());
            writeFile(world.resolve("a.dat"), "different");
            var changed = repo.backup(world, main, null, null);
            repo.deleteSnapshot(Long.toString(changed.snapshotId()));
            var again = repo.backup(world, main, null, null);
            assertEquals(0, again.skippedRegularFiles());
            assertEquals(1, again.changedRegularFiles());
        }
    }

    @Test
    void unchangedCacheRowsAreNeverRewrittenAndExplicitScanStillReads(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world"), db = tmp.resolve("repository.db");
        var main = BackupOptions.defaults("main", "");
        String path = "dimensions/minecraft/overworld/region/r.0.0.mca";
        AnvilRegionWriter.writeRegion(world.resolve(path), Map.of(0, chunk(0, 1)));
        writeFile(world.resolve("a.dat"), "a");
        try (var repo = ForkWorldRepository.open(db);
             var c = DriverManager.getConnection("jdbc:sqlite:" + db);
             var st = c.createStatement()) {
            repo.backup(world, main, null, null);
            for (String op : new String[]{"UPDATE", "DELETE", "INSERT"}) {
                st.execute("CREATE TRIGGER reject_" + op + " BEFORE " + op
                        + " ON scan_cache BEGIN SELECT RAISE(ABORT, 'unexpected cache write'); END");
            }
            assertEquals(1, repo.backup(world, main, null, null).skippedMcaFiles());
            BitSet dirty = new BitSet();
            dirty.set(0);
            var hint = new DirtyHint(false, Map.of(path, dirty), Map.of());
            assertEquals(1, repo.backup(world, main, hint, null).readChunks());
            for (String op : new String[]{"UPDATE", "DELETE", "INSERT"}) st.execute("DROP TRIGGER reject_" + op);
            var full = repo.backup(world, new BackupOptions("main", "manual", "", true, 3, 50), null, null);
            assertEquals(1, full.readChunks());
            assertEquals(0, full.skippedRegularFiles());
            Files.delete(world.resolve(path));
            repo.backup(world, main, null, null);
            try (var rs = st.executeQuery("SELECT count(*) FROM scan_cache WHERE mca_header IS NOT NULL")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
        }
    }


    @Test
    void capturedBytesCannotMaskSameLengthDiskChange(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world");
        writeFile(world.resolve("level.dat"), "disk");
        try (var repo = ForkWorldRepository.open(tmp.resolve("repository.db"))) {
            var main = BackupOptions.defaults("main", "");
            var hint = new DirtyHint(false, Map.of(), Map.of("level.dat", "snap".getBytes(StandardCharsets.UTF_8)));
            repo.backup(world, main, hint, null);
            assertEquals(1, repo.backup(world, main, null, null).changedRegularFiles());
            repo.restore("main", tmp.resolve("recovered"), null);
            assertEquals("disk", Files.readString(tmp.resolve("recovered/level.dat")));
        }
    }

    private static void writeFile(Path path, String content) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private static byte[] randomBytes(Random rng, int len) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) {
            b[i] = (i % 3 == 0) ? (byte) rng.nextInt(32) : (byte) (i & 0x7F);
        }
        return b;
    }
}
