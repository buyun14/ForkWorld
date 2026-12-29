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
import java.util.Map;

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
            assertTrue(tile.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
            String rev = com.google.gson.JsonParser.parseString(status.body()).getAsJsonObject()
                    .get("terrainRevision").getAsString();
            var versioned = HttpRequest.newBuilder(URI.create(tile.uri() + "&rev=" + rev))
                    .header("Authorization", "Bearer test-secret-token").build();
            var cached = client.send(versioned, HttpResponse.BodyHandlers.ofByteArray());
            assertTrue(cached.headers().firstValue("Cache-Control").orElseThrow().contains("immutable"));
            assertArrayEquals(tile.body(), cached.body());
            web.reloadAssets();
            var stale = client.send(versioned, HttpResponse.BodyHandlers.ofByteArray());
            assertTrue(stale.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
        }
    }

    @Test
    void terrainLimitsAndWarmup(@TempDir Path tmp) throws Exception {
        var world = Files.createDirectory(tmp.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "test");
        com.forkworld.core.anvil.AnvilRegionWriter.writeRegion(world.resolve("region/r.0.0.mca"),
                Map.of(0, new com.forkworld.core.anvil.AnvilRegionReader.ChunkEntry(0, 2, 1, new byte[8])));
        try (var repo = ForkWorldRepository.open(tmp.resolve("test.db"));
             var web = new ForkWorldWebServer(repo, null, tmp, "127.0.0.1", 0, "test")) {
            repo.backup(world, BackupOptions.defaults("main", "test"), null, null);
            var pause = new java.util.concurrent.atomic.AtomicBoolean(true);
            web.configureTerrain(2, true, true, true, pause::get);
            web.start();
            web.warmTerrain(1);
            var client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + web.actualPort() + "/api/";
            var status = HttpRequest.newBuilder(URI.create(base + "status")).header("Authorization", "Bearer test").build();
            assertTrue(client.send(status, HttpResponse.BodyHandlers.ofString()).body().contains("\"terrainWarmed\":0"));
            pause.set(false);
            String stats = "";
            for (int i = 0; i < 50; i++) {
                stats = client.send(status, HttpResponse.BodyHandlers.ofString()).body();
                if (stats.contains("\"terrainWarmed\":1")) break;
                Thread.sleep(50);
            }
            assertTrue(stats.contains("\"terrainWarmed\":1"), stats);
            String tile = base + "map/tile?ref=1&dim=minecraft:overworld&tx=0&tz=0";
            for (String bad : new String[]{"&lod=-1", "&lod=5", "&y=-2049", "&y=2048", "&lod=2&compare=1"}) {
                var request = HttpRequest.newBuilder(URI.create(tile + bad)).header("Authorization", "Bearer test").build();
                assertEquals(400, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            }
            var request = HttpRequest.newBuilder(URI.create(tile + "&lod=1&y=-1")).header("Authorization", "Bearer test").build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            for (int i = 0; i < 4 && response.statusCode() == 202; i++) {
                assertTrue(response.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
                response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            }
            assertEquals(200, response.statusCode());
            assertEquals((byte) 0x89, response.body()[0]);
        }
    }

    @Test
    void esmStaticRoutesAndPathTraversalProtection(@TempDir Path tmp) throws Exception {
        try (ForkWorldRepository repo = ForkWorldRepository.open(tmp.resolve("repo.db"));
             ForkWorldWebServer web = new ForkWorldWebServer(repo, null, tmp, "127.0.0.1", 0, "sec")) {
            web.start();
            String base = "http://127.0.0.1:" + web.actualPort();
            HttpClient client = HttpClient.newHttpClient();

            var mainJs = client.send(HttpRequest.newBuilder(URI.create(base + "/js/main.js")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, mainJs.statusCode());
            assertTrue(mainJs.headers().firstValue("Content-Type").orElse("").startsWith("application/javascript"));
            assertEquals("no-cache", mainJs.headers().firstValue("Cache-Control").orElse(""));

            var nestedJs = client.send(HttpRequest.newBuilder(URI.create(base + "/js/pages/map.js")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, nestedJs.statusCode());

            // Traversal / malformed paths must not serve static files
            var traversal = client.send(HttpRequest.newBuilder(URI.create(base + "/js/../index.html")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertNotEquals(200, traversal.statusCode());
            var badExt = client.send(HttpRequest.newBuilder(URI.create(base + "/js/main.txt")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertNotEquals(200, badExt.statusCode());
        }
    }

    @Test
    void authLoginCatalogTagDeleteAndUsercache(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world");
        Path repoDb = tmp.resolve("forkworld/repo.db");
        Files.createDirectories(world);
        Files.createDirectories(repoDb.getParent());
        Files.writeString(world.resolve("level.dat"), "TEST", StandardCharsets.UTF_8);

        // Create usercache.json at server root (parent of repoDir)
        String uuid = "12345678-1234-1234-1234-123456789abc";
        Path usercache = tmp.resolve("usercache.json");
        Files.writeString(usercache, "[{\"uuid\":\"" + uuid + "\",\"name\":\"SteveTest\"}]", StandardCharsets.UTF_8);

        try (ForkWorldRepository repo = ForkWorldRepository.open(repoDb);
             ForkWorldWebServer web = new ForkWorldWebServer(repo, null, tmp.resolve("exports"),
                     "127.0.0.1", 0, "login-secret")) {
            repo.backup(world, BackupOptions.defaults("main", "init"), DirtyHint.empty(), EnvironmentManifest.unknown());
            web.start();
            String base = "http://127.0.0.1:" + web.actualPort();
            HttpClient client = HttpClient.newHttpClient();

            // POST /api/auth rejects bad token, accepts valid token with HttpOnly cookie
            var badAuth = client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"wrong\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, badAuth.statusCode());

            var goodAuth = client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"login-secret\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, goodAuth.statusCode());
            String cookie = goodAuth.headers().firstValue("Set-Cookie").orElse("");
            assertTrue(cookie.contains("forkworld_token=login-secret"));
            assertTrue(cookie.contains("HttpOnly"));

            // No catalog yet -> hasServerCatalog=false, GET /api/catalog -> 404
            var status0 = client.send(HttpRequest.newBuilder(URI.create(base + "/api/status"))
                    .header("Authorization", "Bearer login-secret").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertTrue(status0.body().contains("\"hasServerCatalog\":false"));
            var cat404 = client.send(HttpRequest.newBuilder(URI.create(base + "/api/catalog"))
                    .header("Authorization", "Bearer login-secret").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, cat404.statusCode());

            // Tag create & delete
            var addTag = client.send(HttpRequest.newBuilder(URI.create(base + "/api/tags"))
                    .header("Authorization", "Bearer login-secret")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"v1\",\"ref\":\"1\",\"note\":\"n\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, addTag.statusCode());
            var delTag = client.send(HttpRequest.newBuilder(URI.create(base + "/api/tags/v1"))
                    .header("Authorization", "Bearer login-secret").DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, delTag.statusCode());
            assertTrue(delTag.body().contains("\"deleted\":true"));

            // knownNames from usercache.json
            var players = client.send(HttpRequest.newBuilder(URI.create(base + "/api/players?ref=1"))
                    .header("Authorization", "Bearer login-secret").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, players.statusCode());
            assertTrue(players.body().contains("SteveTest"));

            // Malformed usercache must not break /api/players
            Thread.sleep(20);
            Files.writeString(usercache, "{broken-json", StandardCharsets.UTF_8);
            var players2 = client.send(HttpRequest.newBuilder(URI.create(base + "/api/players?ref=1"))
                    .header("Authorization", "Bearer login-secret").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, players2.statusCode());
            assertTrue(players2.body().contains("\"knownNames\":{}"));

            // Restart with optional items-catalog.json present
            Files.writeString(repoDb.resolveSibling("items-catalog.json"),
                    "{\"names\":{\"test:gem\":\"宝石\"}}", StandardCharsets.UTF_8);
            web.close();
            web.start();
            String base2 = "http://127.0.0.1:" + web.actualPort();
            var status1 = client.send(HttpRequest.newBuilder(URI.create(base2 + "/api/status"))
                    .header("Authorization", "Bearer login-secret").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertTrue(status1.body().contains("\"hasServerCatalog\":true"));
            var cat200 = client.send(HttpRequest.newBuilder(URI.create(base2 + "/api/catalog"))
                    .header("Authorization", "Bearer login-secret").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, cat200.statusCode());
            assertTrue(cat200.body().contains("宝石"));
        }
    }

    @Test
    void modAssetEndpointsScanHotReloadAndCustomUpload(@TempDir Path tmp) throws Exception {
        Path mods = Files.createDirectories(tmp.resolve("mods"));
        Path repoDb = tmp.resolve("forkworld/repo.db");
        Files.createDirectories(repoDb.getParent());
        Path modJar = mods.resolve("demo.jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(modJar))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("assets/demo/lang/zh_cn.json"));
            zip.write("{\"item.demo.gem\":\"演示宝石\"}".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new java.util.zip.ZipEntry("assets/demo/blockstates/ore.json"));
            zip.write("{\"variants\":{\"\":{\"model\":\"demo:block/ore\"}}}".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new java.util.zip.ZipEntry("assets/demo/models/block/ore.json"));
            zip.write("{\"parent\":\"minecraft:block/cube_all\",\"textures\":{\"all\":\"demo:block/ore\"}}".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new java.util.zip.ZipEntry("assets/demo/textures/block/ore.png"));
            var img = new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) img.setRGB(x, y, 0xff11aa55);
            javax.imageio.ImageIO.write(img, "png", zip);
            zip.closeEntry();
        }

        try (var repo = ForkWorldRepository.open(repoDb);
             var cache = new com.forkworld.core.render.ModAssetCache(
                     repoDb.getParent().resolve("asset-cache"),
                     repoDb.resolveSibling(com.forkworld.core.render.MaterialScanner.FILE),
                     mods);
             var web = new ForkWorldWebServer(repo, null, tmp, "127.0.0.1", 0, "asset-tok");
             var client = HttpClient.newHttpClient()) {
            web.attachAssetCache(cache);
            web.start();
            String base = "http://127.0.0.1:" + web.actualPort();

            var st0 = client.send(HttpRequest.newBuilder(URI.create(base + "/api/status"))
                    .header("Authorization", "Bearer asset-tok").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(st0.body().contains("\"stale\":true"));
            assertTrue(st0.body().contains("\"materialColors\":0"));

            // Trigger background assets scan via /api/tasks
            var accept = client.send(HttpRequest.newBuilder(URI.create(base + "/api/tasks"))
                    .header("Authorization", "Bearer asset-tok")
                    .header("X-ForkWorld-Task", "1")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"assets\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, accept.statusCode());
            String id = com.google.gson.JsonParser.parseString(accept.body()).getAsJsonObject().get("id").getAsString();
            String taskJson = "";
            for (int i = 0; i < 60; i++) {
                taskJson = client.send(HttpRequest.newBuilder(URI.create(base + "/api/tasks?id=" + id))
                        .header("Authorization", "Bearer asset-tok").GET().build(),
                        HttpResponse.BodyHandlers.ofString()).body();
                if (taskJson.contains("success") || taskJson.contains("failed")) break;
                Thread.sleep(25);
            }
            assertTrue(taskJson.contains("success"), taskJson);

            // Hot-reloaded palette & stale cleared
            var st1 = client.send(HttpRequest.newBuilder(URI.create(base + "/api/status"))
                    .header("Authorization", "Bearer asset-tok").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(st1.body().contains("\"stale\":false"));
            assertTrue(st1.body().contains("\"materialColors\":1"));

            // Names & on-demand PNG icon
            var names = client.send(HttpRequest.newBuilder(URI.create(base + "/api/assets/names"))
                    .header("Authorization", "Bearer asset-tok").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, names.statusCode());
            assertTrue(names.body().contains("演示宝石"));

            var icon = client.send(HttpRequest.newBuilder(URI.create(base + "/api/assets/icon?id=demo:ore&v=abc"))
                    .header("Authorization", "Bearer asset-tok").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, icon.statusCode());
            assertEquals("image/png", icon.headers().firstValue("Content-Type").orElse(""));
            assertTrue(icon.headers().firstValue("Cache-Control").orElse("").contains("immutable"));
            assertEquals((byte) 0x89, icon.body()[0]);

            var badIcon = client.send(HttpRequest.newBuilder(URI.create(base + "/api/assets/icon?id=bad"))
                    .header("Authorization", "Bearer asset-tok").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badIcon.statusCode());

            // Upload custom catalog & clear
            var noHeader = client.send(HttpRequest.newBuilder(URI.create(base + "/api/assets/upload"))
                    .header("Authorization", "Bearer asset-tok")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"names\":{\"minecraft:dirt\":\"泥土\"}}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, noHeader.statusCode());

            var uploaded = client.send(HttpRequest.newBuilder(URI.create(base + "/api/assets/upload"))
                    .header("Authorization", "Bearer asset-tok")
                    .header("X-ForkWorld-Assets", "1")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"names\":{\"minecraft:dirt\":\"泥土\"}}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, uploaded.statusCode());
            assertTrue(uploaded.body().contains("\"customNameCount\":1"));

            var cleared = client.send(HttpRequest.newBuilder(URI.create(base + "/api/assets/custom"))
                    .header("Authorization", "Bearer asset-tok")
                    .header("X-ForkWorld-Assets", "1")
                    .DELETE().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, cleared.statusCode());
            assertTrue(cleared.body().contains("\"customNameCount\":0"));
        }
    }
}
