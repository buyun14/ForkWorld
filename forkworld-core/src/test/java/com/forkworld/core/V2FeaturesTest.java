package com.forkworld.core;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.BackupOptions;
import com.forkworld.core.model.ChunkHistoryEntry;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.model.RetentionPolicy;
import com.forkworld.core.model.SnapshotInfo;
import com.forkworld.core.render.ChunkTopDownRenderer;
import com.forkworld.core.render.PngEncoder;
import com.forkworld.core.scanner.DirtyHint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class V2FeaturesTest {

    @Test
    void schemaV1AutoMigratesToV2(@TempDir Path tmp) throws Exception {
        Path db = tmp.resolve("v1.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID");
            st.execute("INSERT INTO meta VALUES ('schema_version', '1')");
            st.execute("""
                    CREATE TABLE snapshots (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        uuid TEXT NOT NULL UNIQUE,
                        parent_id INTEGER,
                        branch TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        trigger_reason TEXT NOT NULL,
                        message TEXT NOT NULL DEFAULT '',
                        status TEXT NOT NULL,
                        is_checkpoint INTEGER NOT NULL DEFAULT 0,
                        stats_json TEXT NOT NULL DEFAULT '{}',
                        env_manifest TEXT NOT NULL DEFAULT '{}'
                    )
                    """);
            st.execute("""
                    INSERT INTO snapshots(uuid, branch, created_at, trigger_reason, message, status, is_checkpoint)
                    VALUES ('legacy-uuid-1', 'main', 1000, 'manual', 'old-v1', 'COMMITTED', 1)
                    """);
        }
        try (ForkWorldRepository repo = ForkWorldRepository.open(db)) {
            List<SnapshotInfo> list = repo.listSnapshots("main", 10);
            assertEquals(1, list.size());
            assertEquals("legacy-uuid-1", list.get(0).uuid());
            repo.createTag("v1-keep", "1", "migrated");
            assertEquals(1, repo.resolveSnapshotInfo("v1-keep").id());
        }
    }

    @Test
    void contentHashDeterminismTagsAndGfsRetention(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world");
        Path repoDb = tmp.resolve("repo.db");
        Files.createDirectories(world.resolve("players/data"));
        Files.writeString(world.resolve("level.dat"), "LEVEL_A", StandardCharsets.UTF_8);
        Files.writeString(world.resolve("players/data/p1.dat"), "P1", StandardCharsets.UTF_8);

        try (ForkWorldRepository repo = ForkWorldRepository.open(repoDb)) {
            repo.backup(world, BackupOptions.defaults("main", "s1"), DirtyHint.empty(), EnvironmentManifest.unknown());
            repo.backup(world, BackupOptions.defaults("main", "s2-same"), DirtyHint.empty(), EnvironmentManifest.unknown());
            SnapshotInfo s1 = repo.resolveSnapshotInfo("1");
            SnapshotInfo s2 = repo.resolveSnapshotInfo("2");
            assertFalse(s1.contentHash().isEmpty());
            assertEquals(s1.contentHash(), s2.contentHash(), "Identical world state must yield identical root fingerprint");
            assertEquals(1, s1.playerCount());

            repo.createTag("milestone", "1", "keep forever");
            // Add more snapshots
            Files.writeString(world.resolve("level.dat"), "LEVEL_B", StandardCharsets.UTF_8);
            repo.backup(world, BackupOptions.defaults("main", "s3"), DirtyHint.empty(), EnvironmentManifest.unknown());
            Files.writeString(world.resolve("level.dat"), "LEVEL_C", StandardCharsets.UTF_8);
            repo.backup(world, BackupOptions.defaults("main", "s4"), DirtyHint.empty(), EnvironmentManifest.unknown());

            // Keep only latest=1, 0 hourly/daily/weekly -> #1 MUST survive due to tag, #4 survives as head
            int pruned = repo.pruneWithPolicy("main", new RetentionPolicy(1, 0, 0, 0));
            assertEquals(2, pruned);
            List<SnapshotInfo> remain = repo.listSnapshots("main", 10);
            assertEquals(2, remain.size());
            assertEquals(4, remain.get(0).id());
            assertEquals(1, remain.get(1).id());
            assertTrue(remain.get(1).tags().contains("milestone"));
        }
    }

    @Test
    void pureJavaPngEncoderProducesValidPng() throws Exception {
        int[] px = new int[16 * 16];
        for (int i = 0; i < px.length; i++) px[i] = 0x3B82F6;
        byte[] png = PngEncoder.encodeRgb(16, 16, px);
        assertTrue(png.length > 32);
        // Check PNG magic header 89 50 4E 47 0D 0A 1A 0A
        assertEquals((byte) 0x89, png[0]);
        assertEquals('P', png[1]);
        assertEquals('N', png[2]);
        assertEquals('G', png[3]);

        // Empty chunk render returns valid 128x128 PNG
        byte[] tile = ChunkTopDownRenderer.renderTilePng(0, 0, Map.of(), false, null);
        assertEquals((byte) 0x89, tile[0]);
        assertEquals('P', tile[1]);
    }
}
