package com.forkworld.web;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.engine.SnapshotInspector;
import com.forkworld.core.model.BackupOptions;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.scanner.DirtyHint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ManagementTest {
    private static final String ID = UUID.randomUUID().toString();

    private byte[] player(int custom) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeByte(10); out.writeUTF("");
            out.writeByte(8); out.writeUTF("Dimension"); out.writeUTF("test:planet");
            out.writeByte(9); out.writeUTF("Inventory"); out.writeByte(10); out.writeInt(1);
            out.writeByte(1); out.writeUTF("Slot"); out.writeByte(7);
            out.writeByte(8); out.writeUTF("id"); out.writeUTF("test:key");
            out.writeByte(3); out.writeUTF("count"); out.writeInt(2);
            out.writeByte(10); out.writeUTF("components");
            out.writeByte(3); out.writeUTF("private_field"); out.writeInt(custom);
            out.writeByte(0); out.writeByte(0); out.writeByte(0);
        }
        return bytes.toByteArray();
    }

    @Test void previewLimitsAndComponents() throws Exception {
        var a = PlayerPreview.parse(player(1));
        var b = PlayerPreview.parse(player(2));
        assertNotEquals(a.get("Inventory"), b.get("Inventory"));
        assertFalse(a.toString().contains("private_field"));
        assertThrows(IOException.class, () -> PlayerPreview.parse(new byte[]{10,0,0,9,0,0,1,127,-1,-1,-1}));
        assertThrows(IOException.class, () -> PlayerPreview.parse(new byte[]{10,0,0,8}));
    }

    @Test void indexedReadsAndDownloads(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world");
        Path folder = Files.createDirectories(world.resolve("players/data"));
        Files.writeString(world.resolve("level.dat"), "test");
        byte[] data = player(1);
        Path file = Files.write(folder.resolve(ID + ".dat"), data);
        Files.write(folder.resolve(ID + ".dat_old"), data);
        Files.write(folder.resolve("bad.dat"), data);
        var env = new EnvironmentManifest("26.3", "NeoForge", "119", Map.of("test","1.2"));
        try (var repo = ForkWorldRepository.open(tmp.resolve("测试 db.sqlite"));
             var web = new ForkWorldWebServer(repo, null, tmp, "127.0.0.1", 0, "test")) {
            var reader = new SnapshotInspector(repo.dbPath());
            var opts = BackupOptions.defaults("main", "test");
            repo.backup(world, opts, DirtyHint.empty(), env);
            repo.backup(world, opts, DirtyHint.empty(), EnvironmentManifest.unknown());
            Files.delete(file);
            repo.backup(world, opts, DirtyHint.empty(), env);
            assertEquals(1, reader.players(2).size());
            assertEquals(ID, reader.players(2).getFirst().uuid());
            assertArrayEquals(data, reader.playerData(2, ID));
            var previous = reader.playerUnlessUnchanged(2, ID, null);
            assertNull(reader.playerUnlessUnchanged(1, ID, previous.hash()).data());
            assertEquals(java.util.Map.of("Dimension","test:planet"), PlayerPreview.position(previous.data()));
            assertTrue(reader.players(3).isEmpty());
            assertThrows(IllegalArgumentException.class, () -> reader.playerData(3, ID));
            assertThrows(IllegalArgumentException.class, () -> reader.players(4));
            assertEquals(env, reader.environment(1));
            assertTrue(reader.environment(2).mods().isEmpty());

            Path legacy = Files.createDirectories(world.resolve("playerdata")).resolve(ID + ".dat");
            Files.write(legacy, data);
            repo.backup(world, opts, DirtyHint.empty(), env);
            assertArrayEquals(data, reader.playerData(4, ID));
            Files.delete(legacy);
            repo.backup(world, new BackupOptions("main", "test", "", true, 3, 1), DirtyHint.empty(), env);
            assertTrue(reader.players(5).isEmpty());
            assertThrows(IllegalArgumentException.class, () -> reader.playerData(5, ID));

            web.start();
            String base = "http://127.0.0.1:" + web.actualPort() + "/api/";
            try (var client = HttpClient.newHttpClient()) {
                String export = "players/export?ref=2&uuid=" + ID;
                var req = HttpRequest.newBuilder(URI.create(base + export));
                var handler = HttpResponse.BodyHandlers.ofByteArray();
                assertEquals(401, client.send(req.build(), handler).statusCode());
                req.header("Authorization", "Bearer test");
                var res = client.send(req.build(), handler);
                assertArrayEquals(data, res.body());
                assertTrue(res.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
                assertEquals(400, client.send(req.uri(URI.create(base + export + "/..")).build(), handler).statusCode());
                for (var test : Map.of("players?ref=2", ID, "players?ref=2&uuid=" + ID, "test:key",
                        "environment?ref=1", "1.2").entrySet()) {
                    var response = client.send(req.uri(URI.create(base + test.getKey())).build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, response.statusCode(), response.body());
                    assertTrue(response.body().contains(test.getValue()));
                }
            }
        }
    }
}
