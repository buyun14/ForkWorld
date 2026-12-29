package com.forkworld.core.engine;

import com.forkworld.core.model.ChunkDiffEntry;
import com.forkworld.core.model.DimensionInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MapSnapshotTest {
    private static final String DIM = "minecraft:overworld";

    @Test void growingPrefixTablePreservesEarlierPages() throws Exception {
        try (var conn = DriverManager.getConnection("jdbc:sqlite::memory:");
             var st = conn.createStatement()) {
            st.execute("CREATE TABLE blobs(hash BLOB PRIMARY KEY, raw_size INTEGER, stored_size INTEGER) WITHOUT ROWID");
            st.execute("""
                    WITH RECURSIVE seq(n) AS (VALUES(0) UNION ALL SELECT n+1 FROM seq WHERE n<65536)
                    INSERT INTO blobs SELECT CAST(printf('%08x%024d',n,0) AS BLOB), n, 1 FROM seq
                    """);
            var index = new BlobSizeIndex(conn, Long.MAX_VALUE);
            assertEquals(65537, index.count());
            for (int n : List.of(0, 8191, 8192, 65535, 65536)) {
                byte[] key = "%08x%024d".formatted(n, 0).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                assertEquals(n, index.getOrDefault(key, 0, -1));
            }
        }
    }

    @Test void sharedRegionsAndFullHashComparisons(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("世界.db");
        try (var repo = ForkWorldRepository.open(file);
             var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
             var st = conn.createStatement()) {
            st.executeUpdate("""
                    INSERT INTO snapshots(id,uuid,parent_id,branch,created_at,trigger_reason,status,is_checkpoint)
                    VALUES (1,'a',NULL,'main',0,'test','COMMITTED',1),
                           (2,'b',1,'main',1,'test','COMMITTED',0),
                           (3,'c',1,'fork',2,'test','COMMITTED',0)
                    """);
            // Identical display prefixes and identical size buckets. Only the last byte differs.
            String a = "X'" + "ff".repeat(31) + "00'";
            String b = "X'" + "ff".repeat(32) + "'";
            st.executeUpdate("INSERT INTO blobs VALUES (" + a + ",10,6,0,X''),(" + b + ",20,9,0,X'')");
            st.executeUpdate("""
                    INSERT INTO chunk_deltas(snapshot_id,region_path,slot_index,deleted,blob_hash,timestamp)
                    VALUES (1,'region/r.-1.0.mca',0,0,%1$s,1),
                           (1,'region/r.-1.0.mca',1023,0,%1$s,2),
                           (1,'region/r.0.0.mca',128,0,%2$s,3),
                           (1,'entities/r.0.0.mca',128,0,%2$s,3),
                           (1,'poi/r.0.0.mca',128,0,%2$s,3),
                           (2,'region/r.-1.0.mca',0,0,%2$s,4),
                           (2,'region/r.-1.0.mca',1023,1,NULL,0),
                           (2,'region/r.-1.0.mca',127,0,%1$s,5),
                           (3,'region/r.0.0.mca',128,1,NULL,0)
                    """.formatted(a, b));

            repo.setViewCacheMiB(32);
            var stats = repo.stats();
            assertEquals(Map.of(DIM, 4L), stats.latestChunkCountsByDimension());
            assertEquals(30, stats.totalRawBytes());
            assertEquals(15, stats.totalStoredBytes());
            var parent = List.of(new DimensionInfo(DIM, 3, 40, -32, 0, 0, 31));
            assertEquals(parent, repo.listDimensions("1"));
            assertEquals(List.of(new DimensionInfo(DIM, 2, 20, -32, -1, 0, 31)), repo.listDimensions("3"));
            var diff = repo.diffDimensionChunks("1", "2", DIM);
            assertEquals(4, diff.size());
            assertTrue(diff.contains(new ChunkDiffEntry(-32, 0, ChunkDiffEntry.DiffStatus.MODIFIED, 10, 20, 1, 4)));
            assertTrue(diff.contains(new ChunkDiffEntry(-1, 31, ChunkDiffEntry.DiffStatus.DELETED, 10, 0, 2, 0)));
            assertTrue(diff.contains(new ChunkDiffEntry(-1, 3, ChunkDiffEntry.DiffStatus.ADDED, 0, 10, 0, 5)));
            assertTrue(diff.contains(new ChunkDiffEntry(0, 4, ChunkDiffEntry.DiffStatus.UNCHANGED, 20, 20, 3, 3)));
            repo.listDimensions("1").clear();
            assertEquals(parent, repo.listDimensions("1"));

            repo.setViewCacheMiB(1);
            assertEquals(parent, repo.listDimensions("1"));
            st.executeUpdate("UPDATE blobs SET raw_size=30 WHERE hash=" + a);
            assertEquals(80, repo.listDimensions("1").getFirst().rawBytes());
            repo.setViewCacheMiB(0);
            assertEquals(80, repo.listDimensions("1").getFirst().rawBytes());

            var first = new MapSnapshot(null);
            first.apply(conn, 1, null);
            var second = new MapSnapshot(first);
            second.apply(conn, 2, first);
            long both = first.retain() + second.retain();
            assertTrue(both < first.bytes() + second.bytes());
            assertEquals(both, first.release() + second.release());
            st.executeUpdate("INSERT INTO blobs VALUES (zeroblob(32),0,0,0,X'')");
            var full = new BlobSizeIndex(conn, Long.MAX_VALUE);
            byte[] key = new byte[32];
            assertEquals(0, full.getOrDefault(key, 0, -1));
            key[31] = 1;
            assertEquals(-1, full.getOrDefault(key, 0, -1));
            var limited = new BlobSizeIndex(conn, 1);
            assertFalse(limited.complete());
            assertEquals(50, limited.rawBytes());
        }
    }
}
