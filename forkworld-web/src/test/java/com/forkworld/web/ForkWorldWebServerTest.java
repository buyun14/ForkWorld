package com.forkworld.web;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.BackupOptions;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.scanner.DirtyHint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ForkWorldWebServerTest {

    @Test void confirmationsBindOperationAndExpire() {
        var tokens = new Confirmations<String>();
        long future = System.currentTimeMillis()+60000;
        String a = tokens.issue("restore",future,"source=17");
        assertEquals("source=17",tokens.consume(a,"restore"));
        assertThrows(IllegalArgumentException.class,()->tokens.consume(a,"restore"));
        String b = tokens.issue("reset",future,"area=1");
        assertThrows(IllegalArgumentException.class,()->tokens.consume(b,"restore"));
        String expired = tokens.issue("reset",0,"area=2");
        assertThrows(IllegalArgumentException.class,()->tokens.consume(expired,"reset"));
    }

    @Test void backupTracksActualAcceptanceAndOutcome() {
        var tasks = new WebTasks();
        var done = new java.util.concurrent.CompletableFuture<Long>();
        var bridge = (WebServerBridge) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{WebServerBridge.class}, (proxy, method, args) -> {
                    if ("busy".equals(args[0])) throw new IllegalStateException("busy");
                    return done;
                });
        assertThrows(IllegalStateException.class, () -> tasks.start("backup",bridge,"busy",false,null));
        assertTrue(tasks.list().isEmpty());
        var task = tasks.start("backup",bridge,"manual",false,null);
        assertEquals("running",tasks.task(task.id()).status());
        assertThrows(IllegalStateException.class, () -> tasks.start("gc",null,"",false,()->null));
        done.complete(37L);
        assertEquals(java.util.Map.of("snapshotId",37L),tasks.task(task.id()).result());
        assertTrue(new WebTasks().list().isEmpty());
        var failure = (WebServerBridge) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),new Class[]{WebServerBridge.class}, (proxy, method, args) ->
                        java.util.concurrent.CompletableFuture.failedFuture(new java.io.IOException("disk full")));
        assertEquals("disk full",tasks.start("backup",failure,"",false,null).error());
        assertEquals(2,tasks.list().size());
    }

    @Test void paletteIsOptionalAndLoadedOnlyAtStartup(@TempDir Path tmp) throws Exception {
        Path palette = tmp.resolve("terrain-palette.json");
        try (var repo = ForkWorldRepository.open(tmp.resolve("repo.db"));
             var web = new ForkWorldWebServer(repo, null, tmp, "127.0.0.1", 0, "test");
             var client = HttpClient.newHttpClient()) {
            Files.writeString(palette, """
                    {"fingerprint":"demo","definitions":1,"colors":{"test:rock":1122867}}
                    """);
            web.start();
            Files.writeString(palette, "broken");
            for (int expected : new int[]{1, 0}) {
                var status = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + web.actualPort() + "/api/status"))
                        .header("Authorization","Bearer test").build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, status.statusCode());
                assertEquals(expected, com.google.gson.JsonParser.parseString(status.body())
                        .getAsJsonObject().get("materialColors").getAsInt());
                if (expected == 1) {
                    web.close();
                    web.start();
                }
            }
        }
    }

    @Test void gzipNegotiation() {
        assertTrue(ForkWorldWebServer.acceptsGzip("br, GZip;q=0.8"));
        assertFalse(ForkWorldWebServer.acceptsGzip("gzip;q=0, br"));
        assertFalse(ForkWorldWebServer.acceptsGzip("xgzip"));
        assertFalse(ForkWorldWebServer.acceptsGzip(null));
    }

    @Test void cacheEvictsAndRetriesFailures() throws Exception {
        var cache = new ResponseCache();
        cache.configure(4);
        var value = cache.get("a", () -> new byte[3]);
        assertSame(value, cache.get("a", () -> fail("unexpected reload")));
        cache.get("b", () -> new byte[2]);
        assertNotSame(value, cache.get("a", () -> new byte[3]));
        assertThrows(java.io.IOException.class, () -> cache.get("fail", () -> { throw new java.io.IOException(); }));
        assertSame(value, cache.get("fail", () -> value));
        cache.configure(0);
        assertNotSame(value, cache.get("fail", () -> new byte[3]));
        assertEquals(0L, cache.stats().get("bytes"));
    }

    @Test
    void authAndCoreEndpointsWork(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world");
        Path repoDb = tmp.resolve("repo.db");
        Files.createDirectories(world);
        Files.writeString(world.resolve("level.dat"), "WEB_TEST", StandardCharsets.UTF_8);

        try (ForkWorldRepository repo = ForkWorldRepository.open(repoDb);
             ForkWorldWebServer web = new ForkWorldWebServer(repo, null, tmp.resolve("exports"),
                     "127.0.0.1", 0, "test-secret-token")) {
            repo.backup(world, BackupOptions.defaults("main", "init"), DirtyHint.empty(), EnvironmentManifest.unknown());
            web.start();
            String base = "http://127.0.0.1:" + web.actualPort();
            HttpClient client = HttpClient.newHttpClient();

            // Unauthorized without token
            var unauth = client.send(HttpRequest.newBuilder(URI.create(base + "/api/status")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauth.statusCode());

            // Authorized with Bearer token
            var status = client.send(HttpRequest.newBuilder(URI.create(base + "/api/status"))
                            .header("Authorization", "Bearer test-secret-token").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, status.statusCode());
            assertTrue(status.body().contains("\"onlineServer\":false"));

            var snaps = client.send(HttpRequest.newBuilder(URI.create(base + "/api/snapshots"))
                            .header("Authorization", "Bearer test-secret-token").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, snaps.statusCode());
            assertTrue(snaps.body().contains("shortFingerprint"));

            var jobs = HttpRequest.newBuilder(URI.create(base+"/api/tasks"))
                    .header("Authorization","Bearer test-secret-token");
            var verify = HttpRequest.BodyPublishers.ofString("{\"action\":\"verify\"}");
            assertEquals(400,client.send(jobs.POST(verify).build(),HttpResponse.BodyHandlers.ofString()).statusCode());
            jobs.header("X-ForkWorld-Task","1");
            var backup = HttpRequest.BodyPublishers.ofString("{\"action\":\"backup\"}");
            assertEquals(400,client.send(jobs.POST(backup).build(),HttpResponse.BodyHandlers.ofString()).statusCode());
            var accepted = client.send(jobs.POST(verify).build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(202,accepted.statusCode());
            String id = com.google.gson.JsonParser.parseString(accepted.body()).getAsJsonObject().get("id").getAsString();
            var query = jobs.GET().uri(URI.create(base+"/api/tasks?id="+id)).build();
            String result = "";
            for (int attempt=0;attempt<50;attempt++) {
                result = client.send(query,HttpResponse.BodyHandlers.ofString()).body();
                if (result.contains("success")) break;
                Thread.sleep(20);
            }
            assertTrue(result.contains("success"),result);

            // Static HTML UI served
            var html = client.send(HttpRequest.newBuilder(URI.create(base + "/?token=test-secret-token")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, html.statusCode());
            assertTrue(html.body().contains("ForkWorld"));
            assertTrue(html.body().contains("atlasCompare"));
            var rule=HttpRequest.newBuilder(URI.create(base+"/api/atlas/rules?dim=minecraft:overworld"))
                    .header("Authorization","Bearer test-secret-token")
                    .POST(HttpRequest.BodyPublishers.ofString("""
                          {"name":"base","zone":{"mode":"protect","x1":-1,"x2":2,"z1":3,"z2":5},"days":0,"baseline":0}
                          """));
            assertEquals(400,client.send(rule.build(),HttpResponse.BodyHandlers.ofString()).statusCode());
            var saved=client.send(rule.header("X-ForkWorld-Atlas","1").build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(200,saved.statusCode());
            assertTrue(saved.body().contains("protect"));
            var layers=HttpRequest.newBuilder(URI.create(base+"/api/atlas/layers?dim=minecraft:overworld"));
            assertEquals(401,client.send(layers.build(),HttpResponse.BodyHandlers.ofString()).statusCode());
            assertTrue(client.send(layers.header("Authorization","Bearer test-secret-token").build(),
                    HttpResponse.BodyHandlers.ofString()).body().contains("base"));

            // Tile endpoint returns valid PNG even for empty region
            var tile = client.send(HttpRequest.newBuilder(URI.create(base + "/api/map/tile?ref=1&dim=minecraft:overworld&tx=0&tz=0"))
                            .header("Authorization", "Bearer test-secret-token").GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, tile.statusCode());
            assertEquals("image/png", tile.headers().firstValue("Content-Type").orElse(""));
            assertEquals((byte) 0x89, tile.body()[0]);
        }
    }
}
