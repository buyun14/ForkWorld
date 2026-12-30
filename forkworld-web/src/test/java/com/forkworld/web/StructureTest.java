package com.forkworld.web;

import com.forkworld.core.anvil.*;
import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.BackupOptions;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.net.URI;
import java.net.http.*;
import java.util.Map;
import java.sql.DriverManager;
import static org.junit.jupiter.api.Assertions.*;

class StructureTest {
    @TempDir Path tmp;
    private static final String DIM = "unbound:io";
    private static final String ID = "unbound:io_loki_bell";
    private Path world, region;
    private final BackupOptions full = new BackupOptions("main","manual","",true,3,50);

    private static void field(DataOutputStream out, int type, String name) throws IOException {
        out.writeByte(type);
        out.writeUTF(name);
    }

    private static byte[] nbt(boolean valid) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            field(out,10,"");
            field(out,10,"structures");
            field(out,10,"References");
            field(out,12,ID);
            out.writeInt(1);
            out.writeLong(123);
            out.writeByte(0);
            field(out,10,"starts");
            field(out,10,ID);
            field(out,8,"id");
            out.writeUTF(valid ? ID : "INVALID");
            field(out,9,"Children");
            out.writeByte(10);
            out.writeInt(2);
            for (int n : new int[]{0,10}) {
                field(out,11,"BB");
                out.writeInt(6);
                for (int v : new int[]{-23,70,1,-12,80,8}) out.writeInt(v+n);
                out.writeByte(0);
            }
            out.writeInt(0);
        }
        return bytes.toByteArray();
    }

    private void write(boolean valid) throws Exception {
        AnvilRegionWriter.writeRegion(region,Map.of(
                31,new AnvilRegionReader.ChunkEntry(31,2,12,nbt(valid)),
                30,new AnvilRegionReader.ChunkEntry(30,2,12,nbt(false)),
                29,new AnvilRegionReader.ChunkEntry(29,2,12,new byte[]{10,0,6,'s','t','a','r','t','s',10})));
    }

    @BeforeEach void setup() throws Exception {
        world = Files.createDirectory(tmp.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "test");
        region = world.resolve("dimensions/unbound/io/region/r.-1.0.mca");
        write(true);
    }

    @Test void followsSnapshotWithoutStaleHits() throws Exception {
        try (var repo = ForkWorldRepository.open(tmp.resolve("db"))) {
            repo.backup(world,full,null,null);
            repo.backup(world,full,null,null);
            var hits = repo.structures("2",DIM,0).starts();
            assertEquals(1,hits.size());
            assertEquals(-23,hits.getFirst().x1());
            assertEquals(90,hits.getFirst().y2());
            assertEquals(18,hits.getFirst().z2());
            assertEquals(ID,hits.getFirst().id());
            assertTrue(repo.structures("2","minecraft:overworld",0).starts().isEmpty());
            write(false);
            repo.backup(world,full,null,null);
            assertTrue(repo.structures("3",DIM,0).starts().isEmpty());
            Files.delete(region);
            repo.backup(world,full,null,null);
            assertTrue(repo.structures("4",DIM,0).starts().isEmpty());
            assertEquals(hits,repo.structures("1",DIM,0).starts());
            repo.listRegionChunks("1",DIM);
            assertEquals(hits,repo.structures("1",DIM,0).starts());
            repo.setViewCacheMiB(0);
            assertEquals(hits,repo.structures("1",DIM,0).starts());
            assertTrue(repo.structures("4",DIM,0).starts().isEmpty());
        }
    }

    @Test void coldPagesUseStableCursorsAndRespectDeletion() throws Exception {
        var rows = new java.util.HashMap<Integer,AnvilRegionReader.ChunkEntry>();
        for (int i=0; i<32; i++) rows.put(i,new AnvilRegionReader.ChunkEntry(i,2,1,nbt(true)));
        AnvilRegionWriter.writeRegion(region,rows);
        try (var repo = ForkWorldRepository.open(tmp.resolve("db"))) {
            repo.setViewCacheMiB(0);
            repo.backup(world,full,null,null);
            var page = repo.structures("1",DIM,0);
            assertTrue(page.next()>0);
            int total = page.starts().size();
            while (page.next()!=0) {
                long prev = page.next();
                page = repo.structures("1",DIM,prev);
                assertTrue(page.next()==0 || page.next()>prev);
                total += page.starts().size();
            }
            assertEquals(32,total);
            Files.delete(region);
            repo.backup(world,full,null,null);
            assertTrue(repo.structures("2",DIM,0).starts().isEmpty());
        }
    }

    @Test void oldSnapshotsOnlyBackfillExplicitAreas() throws Exception {
        Path db = tmp.resolve("db");
        try (var repo = ForkWorldRepository.open(db)) { repo.backup(world,full,null,null); }
        try (var conn = DriverManager.getConnection("jdbc:sqlite:"+db); var st = conn.createStatement()) {
            st.execute("DROP TABLE structure_starts");
        }
        Files.delete(region);
        try (var repo = ForkWorldRepository.open(db);
             var web = new ForkWorldWebServer(repo,null,tmp,"127.0.0.1",0,"local-test");
             var http = HttpClient.newHttpClient()) {
            assertTrue(repo.structures("1",DIM,0).starts().isEmpty());
            assertThrows(IllegalArgumentException.class,() -> repo.checkStructures("1",DIM,-16,0,0,0));
            web.start();
            var uri = URI.create("http://127.0.0.1:"+web.actualPort()+"/api/map/structures?ref=1&dim=unbound:io&x1=-3&z1=0&x2=-1&z2=0");
            var request = HttpRequest.newBuilder(uri);
            var body = HttpResponse.BodyHandlers.ofString();
            assertEquals(401,http.send(request.build(),body).statusCode());
            request.header("Authorization","Bearer local-test").POST(HttpRequest.BodyPublishers.noBody());
            assertEquals(400,http.send(request.build(),body).statusCode());
            request.header("X-ForkWorld-Structures","1");
            var result = http.send(request.build(),body);
            assertEquals(200,result.statusCode(),result.body());
            assertTrue(result.body().contains("\"starts\":1"),result.body());
            assertEquals(429,http.send(request.build(),body).statusCode());
            assertTrue(http.send(request.GET().build(),body).body().contains(ID));
        }
    }
}
