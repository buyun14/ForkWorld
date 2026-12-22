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

            // Static HTML UI served
            var html = client.send(HttpRequest.newBuilder(URI.create(base + "/?token=test-secret-token")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, html.statusCode());
            assertTrue(html.body().contains("ForkWorld"));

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
