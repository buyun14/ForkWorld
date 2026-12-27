package com.forkworld.web;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.BackupOptions;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.scanner.DirtyHint;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

import static org.junit.jupiter.api.Assertions.*;

class PlayerRecoveryTest {
    @TempDir Path tmp;
    private final String uuid = UUID.randomUUID().toString();
    private final EnvironmentManifest env = new EnvironmentManifest("26.3", "neo", "1", Map.of("test","1"));
    private final PlayerRecovery.Request request = new PlayerRecovery.Request(1, uuid,
            new PlayerPatch.Selection(List.of(1), List.of(), true, true, true));
    private Path world, db, file;
    private byte[] source, original;

    private byte[] data(int n, boolean riding) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeByte(10); out.writeUTF("");
            out.writeByte(3); out.writeUTF("DataVersion"); out.writeInt(5100);
            out.writeByte(8); out.writeUTF("Dimension"); out.writeUTF("test:planet" + n);
            out.writeByte(9); out.writeUTF("Pos"); out.writeByte(6); out.writeInt(3);
            for (int k = 0; k < 3; k++) out.writeDouble(n + k + .5);
            out.writeByte(3); out.writeUTF("XpLevel"); out.writeInt(n);
            out.writeByte(3); out.writeUTF("XpTotal"); out.writeInt(n * 20);
            out.writeByte(5); out.writeUTF("XpP"); out.writeFloat(n / 10f);
            out.writeByte(5); out.writeUTF("Health"); out.writeFloat(10+n);
            for (String key : List.of("Inventory","EnderItems")) {
                out.writeByte(9); out.writeUTF(key); out.writeByte(10);
                int count = key.equals("Inventory") ? 2 : n;
                out.writeInt(count);
                for (int i = 0; i < count; i++) {
                    out.writeByte(10); out.writeUTF("components");
                    out.writeByte(3); out.writeUTF("minecraft:damage"); out.writeInt(n);
                    out.writeByte(0);
                    out.writeByte(1); out.writeUTF("Slot"); out.writeByte(i);
                    out.writeByte(8); out.writeUTF("id"); out.writeUTF("test:key");
                    out.writeByte(0);
                }
            }
            if (riding) { out.writeByte(10); out.writeUTF("RootVehicle"); out.writeByte(0); }
            out.writeByte(8); out.writeUTF("secret"); out.writeUTF("preserve_" + n);
            out.writeByte(0);
        }
        return bytes.toByteArray();
    }

    @BeforeEach void init() throws Exception {
        world = Files.createDirectory(tmp.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "world");
        file = Files.createDirectories(world.resolve("players/data")).resolve(uuid + ".dat");
        Files.write(file, source = data(1,false));
        db = tmp.resolve("repo.db");
        try (var repo = ForkWorldRepository.open(db)) {
            repo.backup(world, BackupOptions.defaults("main","old"), DirtyHint.empty(), env);
        }
        Files.write(file, original = data(2,false));
    }

    private String preview(PlayerRecovery service) throws IOException {
        return (String) service.preview(request).get("token");
    }

    private void verify() throws Exception {
        byte[] data = Files.readAllBytes(file);
        var merged = PlayerPreview.parse(data);
        var old = PlayerPreview.parse(source);
        var before = PlayerPreview.parse(original);
        for (String key : List.of("XpLevel","XpTotal","XpP","Pos","Dimension","EnderItems"))
            assertEquals(old.get(key), merged.get(key));
        assertEquals(before.get("Health"), merged.get("Health"));
        var inventory = (List<?>) merged.get("Inventory");
        assertEquals(((List<?>) before.get("Inventory")).getFirst(), inventory.getFirst());
        assertEquals(((List<?>) old.get("Inventory")).getLast(), inventory.getLast());
        assertTrue(inventory.toString().contains("minecraft:damage=1"));
        try (var in = new GZIPInputStream(new ByteArrayInputStream(data))) {
            assertTrue(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1).contains("preserve_2"));
        }
    }

    @Test void offlineAndProtection() throws Exception {
        var service = new PlayerRecovery(db,world,null);
        String token = preview(service);
        var result = service.confirm(token);
        assertArrayEquals(original, Files.readAllBytes(Path.of((String) result.get("backup"))));
        assertThrows(IllegalArgumentException.class, () -> service.confirm(token));
        verify();
    }

    @Test void authenticatedQueueThroughWeb() throws Exception {
        var service = new PlayerRecovery(db,world,env);
        try (var repo = ForkWorldRepository.open(db);
             var web = new ForkWorldWebServer(repo,null,tmp,"127.0.0.1",0,"test");
             var client = java.net.http.HttpClient.newHttpClient()) {
            web.enablePlayerRecovery(service);
            web.start();
            var json = new com.google.gson.Gson();
            var http = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                    "http://127.0.0.1:" + web.actualPort() + "/api/players/recover"))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json.toJson(request)));
            var text = java.net.http.HttpResponse.BodyHandlers.ofString();
            assertEquals(401, client.send(http.build(), text).statusCode());
            http.header("Authorization","Bearer test");
            assertEquals(400, client.send(http.build(), text).statusCode());
            http.header("X-ForkWorld-Player","1");
            var preview = client.send(http.build(), text);
            assertEquals(200, preview.statusCode(), preview.body());
            assertTrue(preview.body().contains("已有同 ID"));
            String token = json.fromJson(preview.body(),com.google.gson.JsonObject.class).get("token").getAsString();
            http.POST(java.net.http.HttpRequest.BodyPublishers.ofString(json.toJson(Map.of("token",token))));
            assertEquals(200,client.send(http.build(),text).statusCode());
            assertEquals(400,client.send(http.build(),text).statusCode());
            assertArrayEquals(original, Files.readAllBytes(file));
        }
        new PlayerRecovery(db,world,env).onStarting();
        verify();
    }

    @Test void startupAndCancel() throws Exception {
        var service = new PlayerRecovery(db,world,env);
        var queued = service.confirm(preview(service));
        service.cancel(queued.get("id").toString());
        service.onStarting();
        assertArrayEquals(original, Files.readAllBytes(file));
        service.confirm(preview(service));
        assertArrayEquals(original, Files.readAllBytes(file));
        new PlayerRecovery(db,world,env).onStarting();
        assertFalse(service.status().containsKey("pending"));
        verify();
    }

    @Test void guards() throws Exception {
        var service = new PlayerRecovery(db,world,null);
        try (var lock = FileChannel.open(world.resolve("session.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE); var held = lock.lock()) {
            assertThrows(IOException.class, () -> service.confirm(preview(service)));
        }
        String token = preview(service);
        Files.write(file, data(3,false));
        assertThrows(IllegalArgumentException.class, () -> service.confirm(token));
        assertThrows(IllegalArgumentException.class, () -> PlayerPatch.merge(data(3,true), source, request.selection()));
        var online = new PlayerRecovery(db,world,env);
        online.confirm(preview(online));
        Files.write(file, original);
        assertThrows(IOException.class, online::onStarting);
        assertArrayEquals(original, Files.readAllBytes(file));
        online.confirm(preview(online));
        assertThrows(IOException.class, () -> new PlayerRecovery(db,world,EnvironmentManifest.unknown()).onStarting());
        assertArrayEquals(original, Files.readAllBytes(file));
    }
}
