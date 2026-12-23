package com.forkworld.web;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.BackupResult;
import com.forkworld.core.model.ChunkDiffEntry;
import com.forkworld.core.model.ChunkHistoryEntry;
import com.forkworld.core.model.ChunkPayload;
import com.forkworld.core.model.ChunkSummary;
import com.forkworld.core.model.DiffResult;
import com.forkworld.core.model.DimensionInfo;
import com.forkworld.core.model.GcStats;
import com.forkworld.core.model.RepositoryStats;
import com.forkworld.core.model.RestoreResult;
import com.forkworld.core.model.SnapshotInfo;
import com.forkworld.core.model.TagInfo;
import com.forkworld.core.model.VerifyReport;
import com.forkworld.core.render.ChunkTopDownRenderer;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;

/**
 * Lightweight embedded Web management server using JDK 25 built-in HttpServer.
 * Zero external web framework dependencies; serves REST APIs, on-demand LRU-cached
 * terrain/diff PNG tiles, and an offline-capable HTML5 Canvas 2D SPA.
 */
public final class ForkWorldWebServer implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("ForkWorld-Web");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final String COOKIE_NAME = "forkworld_token";
    private static final int TILE_CACHE_CAPACITY = 256;

    private final ForkWorldRepository repository;
    private final WebServerBridge bridge;
    private final Path exportDir;
    private final String bindHost;
    private final int requestedPort;
    private final String token;
    private final Map<String, byte[]> tileCache;
    private HttpServer server;

    public ForkWorldWebServer(ForkWorldRepository repository, WebServerBridge bridge,
                              Path exportDir, String bindHost, int port, String configuredToken) {
        this.repository = repository;
        this.bridge = bridge;
        this.exportDir = exportDir;
        this.bindHost = (bindHost == null || bindHost.isBlank()) ? "127.0.0.1" : bindHost.trim();
        this.requestedPort = port;
        this.token = (configuredToken == null || configuredToken.isBlank()) ? generateToken() : configuredToken.trim();
        this.tileCache = Collections.synchronizedMap(new LinkedHashMap<>(128, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                return size() > TILE_CACHE_CAPACITY;
            }
        });
    }

    public static String generateToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public synchronized void start() throws IOException {
        if (server != null) return;
        server = HttpServer.create(new InetSocketAddress(bindHost, requestedPort), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handleRequest);
        server.start();
        LOGGER.info("ForkWorld Web UI listening at http://{}:{}/?token={}", bindHost, actualPort(), token);
    }

    public synchronized boolean isRunning() {
        return server != null;
    }

    public int actualPort() {
        return server != null ? server.getAddress().getPort() : requestedPort;
    }

    public String token() {
        return token;
    }

    public String accessUrl() {
        String displayHost = "0.0.0.0".equals(bindHost) ? "localhost" : bindHost;
        return "http://" + displayHost + ":" + actualPort() + "/?token=" + token;
    }

    public void clearTileCache() {
        tileCache.clear();
    }

    @Override
    public synchronized void close() {
        if (server != null) {
            server.stop(1);
            server = null;
            LOGGER.info("ForkWorld Web UI stopped.");
        }
    }

    private void handleRequest(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());

        try {
            // Static UI assets served with cookie bootstrap when ?token=... is present
            if (path.equals("/") || path.equals("/index.html") || path.equals("/app.js") || path.equals("/style.css")) {
                String qTok = query.get("token");
                if (qTok != null && qTok.equals(token)) {
                    ex.getResponseHeaders().add("Set-Cookie",
                            COOKIE_NAME + "=" + token + "; Path=/; HttpOnly; SameSite=Strict");
                }
                serveStatic(ex, path.equals("/") ? "/index.html" : path);
                return;
            }

            // All /api/* endpoints require valid token via header, query param, or session cookie
            if (!isAuthorized(ex, query)) {
                sendJson(ex, 401, Map.of("error", "Unauthorized: missing or invalid ForkWorld access token"));
                return;
            }

            if (path.startsWith("/api/")) {
                handleApi(ex, method, path, query);
            } else {
                sendJson(ex, 404, Map.of("error", "Not found: " + path));
            }
        } catch (IllegalArgumentException e) {
            sendJson(ex, 400, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            LOGGER.warn("Web API error on {} {}: {}", method, path, e.getMessage());
            sendJson(ex, 500, Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        } finally {
            ex.close();
        }
    }

    private void handleApi(HttpExchange ex, String method, String path, Map<String, String> q) throws IOException {
        if (path.startsWith("/api/atlas/")) {
            var policies=repository.policies();
            String dim=requireParam(q,"dim");
            if (method.equals("GET") && path.equals("/api/atlas/layers")) {
                sendJson(ex,200,Map.of("rules",policies.rules(dim),"activity",policies.activity(dim)));
                return;
            }
            if (method.equals("GET") && path.equals("/api/atlas/compare")) {
                var report=repository.previewAtlas(requireParam(q,"from"),requireParam(q,"to"),dim);
                sendJson(ex,200,report);
                return;
            }
            if (method.equals("POST")) {
                if (!"1".equals(ex.getRequestHeaders().getFirst("X-ForkWorld-Atlas")))
                    throw new IllegalArgumentException("Missing Atlas request header");
                JsonObject body=readJsonBody(ex);
                if (path.equals("/api/atlas/rules")) {
                    var zone=GSON.fromJson(body.get("zone"),ForkWorldRepository.Zone.class);
                    policies.add(dim,body.get("name").getAsString(),zone,
                            body.get("baseline").getAsLong(),body.get("days").getAsInt());
                    sendJson(ex,200,policies.rules(dim));
                    return;
                }
                if (path.equals("/api/atlas/remove")) {
                    long id=body.get("id").getAsLong();
                    if (policies.rules(dim).stream().noneMatch(rule -> rule.id()==id))
                        throw new IllegalArgumentException("Unknown Atlas rule");
                    policies.delete(id);
                    sendJson(ex,200,policies.rules(dim));
                    return;
                }
                if (path.equals("/api/atlas/export")) {
                    Path root=exportDir==null ? repository.dbPath().getParent().resolve("exports") : exportDir;
                    java.nio.file.Files.createDirectories(root);
                    var target=root.resolve("atlas-"+java.util.UUID.randomUUID());
                    var result=policies.export(dim,body.get("from").getAsLong(),body.get("to").getAsLong(),target);
                    sendJson(ex,200,Map.of("path",target.toString(),"retained",result.restoredChunks()));
                    return;
                }
            }
        }
        if ("GET".equals(method) && path.equals("/api/status")) {
            RepositoryStats stats = repository.stats();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("onlineServer", bridge != null && bridge.isOnlineServer());
            out.put("repoPath", repository.dbPath().toString());
            out.put("stats", stats);
            out.put("compressionPercent", Math.round(stats.compressionRatio() * 1000.0) / 10.0);
            out.put("branches", repository.listBranches());
            out.put("tags", repository.listTags());
            out.put("pendingOps", repository.listPendingOps());
            if (bridge != null) {
                out.put("live", bridge.getLiveServerStatus());
            }
            sendJson(ex, 200, out);
            return;
        }

        if ("GET".equals(method) && path.equals("/api/snapshots")) {
            String branch = q.get("branch");
            int limit = parseInt(q.get("limit"), 100);
            List<SnapshotInfo> list = repository.listSnapshots(branch, limit);
            List<Map<String, Object>> payload = new ArrayList<>(list.size());
            for (SnapshotInfo s : list) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", s.id());
                m.put("uuid", s.uuid());
                m.put("parentId", s.parentId());
                m.put("branch", s.branch());
                m.put("createdAtMillis", s.createdAtMillis());
                m.put("triggerReason", s.triggerReason());
                m.put("message", s.message());
                m.put("isCheckpoint", s.isCheckpoint());
                m.put("contentHash", s.contentHash());
                m.put("shortFingerprint", s.shortFingerprint());
                m.put("logicalBytes", s.logicalBytes());
                m.put("logicalHuman", BackupResult.humanBytes(s.logicalBytes()));
                m.put("chunkCount", s.chunkCount());
                m.put("playerCount", s.playerCount());
                m.put("hotspotSummary", s.hotspotSummary());
                m.put("tags", s.tags());
                m.put("modCount", s.envManifest().mods().size());
                m.put("mcVersion", s.envManifest().minecraftVersion());
                m.put("statsJson", s.statsJson());
                payload.add(m);
            }
            sendJson(ex, 200, payload);
            return;
        }

        if ("GET".equals(method) && path.equals("/api/branches")) {
            sendJson(ex, 200, repository.listBranches());
            return;
        }

        if ("POST".equals(method) && path.equals("/api/branches")) {
            JsonObject body = readJsonBody(ex);
            String name = body.get("name").getAsString();
            String from = body.has("from") && !body.get("from").isJsonNull() ? body.get("from").getAsString() : null;
            String desc = body.has("description") ? body.get("description").getAsString() : "";
            sendJson(ex, 200, repository.createBranch(name, from, desc));
            return;
        }

        if ("GET".equals(method) && path.equals("/api/tags")) {
            sendJson(ex, 200, repository.listTags());
            return;
        }

        if ("POST".equals(method) && path.equals("/api/tags")) {
            JsonObject body = readJsonBody(ex);
            String name = body.get("name").getAsString();
            String ref = body.get("ref").getAsString();
            String note = body.has("note") ? body.get("note").getAsString() : "";
            sendJson(ex, 200, repository.createTag(name, ref, note));
            return;
        }

        if ("DELETE".equals(method) && path.startsWith("/api/tags/")) {
            String name = URLDecoder.decode(path.substring("/api/tags/".length()), StandardCharsets.UTF_8);
            boolean removed = repository.deleteTag(name);
            sendJson(ex, 200, Map.of("deleted", removed, "name", name));
            return;
        }

        if ("GET".equals(method) && path.equals("/api/diff")) {
            String a = requireParam(q, "a");
            String b = requireParam(q, "b");
            DiffResult diff = repository.diff(a, b);
            sendJson(ex, 200, diff);
            return;
        }

        if ("GET".equals(method) && path.equals("/api/map/dimensions")) {
            String ref = requireParam(q, "ref");
            List<DimensionInfo> dims = repository.listDimensions(ref);
            sendJson(ex, 200, dims);
            return;
        }

        if ("GET".equals(method) && path.equals("/api/map/chunks")) {
            String ref = requireParam(q, "ref");
            String dim = requireParam(q, "dim");
            String compare = q.get("compare");
            if (compare != null && !compare.isBlank() && !compare.equals(ref)) {
                List<ChunkDiffEntry> entries = repository.diffDimensionChunks(ref, compare, dim);
                List<int[]> compact = new ArrayList<>(entries.size());
                // [x, z, size, ts, statusCode] (0=unchanged, 1=added, 2=modified, 3=deleted)
                for (ChunkDiffEntry e : entries) {
                    int code = switch (e.status()) {
                        case ADDED -> 1;
                        case MODIFIED -> 2;
                        case DELETED -> 3;
                        default -> 0;
                    };
                    compact.add(new int[]{e.chunkX(), e.chunkZ(), Math.max(e.rawSizeB(), e.rawSizeA()),
                            Math.max(e.timestampB(), e.timestampA()), code});
                }
                sendJson(ex, 200, Map.of("mode", "diff", "ref", ref, "compare", compare, "dim", dim, "chunks", compact));
            } else {
                List<ChunkSummary> list = repository.listRegionChunks(ref, dim);
                List<int[]> compact = new ArrayList<>(list.size());
                for (ChunkSummary c : list) {
                    compact.add(new int[]{c.chunkX(), c.chunkZ(), c.rawSize(), c.timestamp(), 0});
                }
                sendJson(ex, 200, Map.of("mode", "single", "ref", ref, "dim", dim, "chunks", compact));
            }
            return;
        }

        if ("GET".equals(method) && path.equals("/api/map/tile")) {
            String ref = requireParam(q, "ref");
            String dim = requireParam(q, "dim");
            int tx = Integer.parseInt(requireParam(q, "tx"));
            int tz = Integer.parseInt(requireParam(q, "tz"));
            String compare = q.get("compare");
            boolean isNether = dim.contains("nether");

            String cacheKey = ref + "|" + (compare == null ? "" : compare) + "|" + dim + "|" + tx + "|" + tz;
            byte[] png = tileCache.get(cacheKey);
            if (png == null) {
                Map<Long, byte[]> nbts = repository.readTileChunkNbts(ref, dim, tx, tz);
                Map<Long, ChunkDiffEntry.DiffStatus> diffOverlay = null;
                if (compare != null && !compare.isBlank() && !compare.equals(ref)) {
                    diffOverlay = new HashMap<>();
                    List<ChunkDiffEntry> diffs = repository.diffDimensionChunks(ref, compare, dim);
                    int minX = tx * 16, maxX = minX + 15, minZ = tz * 16, maxZ = minZ + 15;
                    for (ChunkDiffEntry d : diffs) {
                        if (d.chunkX() >= minX && d.chunkX() <= maxX && d.chunkZ() >= minZ && d.chunkZ() <= maxZ
                                && d.status() != ChunkDiffEntry.DiffStatus.UNCHANGED) {
                            diffOverlay.put(ChunkTopDownRenderer.packKey(d.chunkX(), d.chunkZ()), d.status());
                        }
                    }
                }
                png = ChunkTopDownRenderer.renderTilePng(tx, tz, nbts, isNether, diffOverlay);
                tileCache.put(cacheKey, png);
            }
            sendBytes(ex, 200, "image/png", png);
            return;
        }

        if ("GET".equals(method) && path.equals("/api/map/chunk-history")) {
            String dim = requireParam(q, "dim");
            int cx = Integer.parseInt(requireParam(q, "x"));
            int cz = Integer.parseInt(requireParam(q, "z"));
            List<ChunkHistoryEntry> history = repository.getChunkHistory(dim, cx, cz, 50);
            sendJson(ex, 200, history);
            return;
        }

        if ("GET".equals(method) && path.equals("/api/map/chunk-preview")) {
            String ref = requireParam(q, "ref");
            String dim = requireParam(q, "dim");
            int cx = Integer.parseInt(requireParam(q, "x"));
            int cz = Integer.parseInt(requireParam(q, "z"));
            Optional<ChunkPayload> payload = repository.readChunkRawBytes(ref, "region", dim, cx, cz);
            if (payload.isEmpty()) {
                sendJson(ex, 404, Map.of("error", "Chunk not present in snapshot " + ref));
                return;
            }
            byte[] png = ChunkTopDownRenderer.renderSingleChunkPng(payload.get().rawNbt(), dim.contains("nether"));
            sendBytes(ex, 200, "image/png", png);
            return;
        }

        if ("POST".equals(method) && path.equals("/api/actions/verify")) {
            JsonObject body = readJsonBody(ex);
            String ref = body.has("ref") && !body.get("ref").isJsonNull() ? body.get("ref").getAsString() : null;
            VerifyReport rep = repository.verify(ref);
            sendJson(ex, 200, rep);
            return;
        }

        if ("POST".equals(method) && path.equals("/api/actions/gc")) {
            GcStats gc = repository.gc(false);
            tileCache.clear();
            sendJson(ex, 200, gc);
            return;
        }

        if ("POST".equals(method) && path.equals("/api/actions/export")) {
            JsonObject body = readJsonBody(ex);
            String ref = body.get("ref").getAsString();
            String name = body.has("name") ? body.get("name").getAsString() : "export-" + System.currentTimeMillis();
            String safeName = name.replaceAll("[^a-zA-Z0-9._-]", "_");
            Path out = (exportDir == null ? repository.dbPath().getParent().resolve("exports") : exportDir)
                    .resolve(safeName).normalize();
            RestoreResult res = repository.restore(ref, out, null, false);
            sendJson(ex, 200, res);
            return;
        }

        if ("POST".equals(method) && path.equals("/api/actions/backup")) {
            if (bridge == null || !bridge.isOnlineServer()) {
                sendJson(ex, 400, Map.of("error", "Online backup is only available when running inside Minecraft server."));
                return;
            }
            JsonObject body = readJsonBody(ex);
            String msg = body.has("message") ? body.get("message").getAsString() : "web-ui";
            boolean full = body.has("full") && body.get("full").getAsBoolean();
            bridge.triggerBackup(msg, full);
            sendJson(ex, 202, Map.of("status", "started", "message", msg));
            return;
        }

        if ("POST".equals(method) && path.equals("/api/actions/chunk-restore")) {
            if (bridge == null || !bridge.isOnlineServer()) {
                sendJson(ex, 400, Map.of("error", "Hot chunk restore requires a live Minecraft server."));
                return;
            }
            JsonObject body = readJsonBody(ex);
            if (body.has("confirmToken") && !body.get("confirmToken").getAsString().isBlank()) {
                WebServerBridge.HotOpResult res = bridge.executeChunkRestore(body.get("confirmToken").getAsString());
                tileCache.clear();
                sendJson(ex, 200, res);
            } else {
                WebServerBridge.HotOpPreview preview = bridge.previewChunkRestore(
                        body.get("ref").getAsString(),
                        body.get("dim").getAsString(),
                        body.get("x1").getAsInt(),
                        body.get("z1").getAsInt(),
                        body.get("x2").getAsInt(),
                        body.get("z2").getAsInt()
                );
                sendJson(ex, 200, preview);
            }
            return;
        }

        if ("POST".equals(method) && path.equals("/api/actions/chunk-reset")) {
            if (bridge == null || !bridge.isOnlineServer()) {
                sendJson(ex, 400, Map.of("error", "Hot chunk reset requires a live Minecraft server."));
                return;
            }
            JsonObject body = readJsonBody(ex);
            if (body.has("confirmToken") && !body.get("confirmToken").getAsString().isBlank()) {
                WebServerBridge.HotOpResult res = bridge.executeChunkReset(body.get("confirmToken").getAsString());
                tileCache.clear();
                sendJson(ex, 200, res);
            } else {
                WebServerBridge.HotOpPreview preview = bridge.previewChunkReset(
                        body.get("dim").getAsString(),
                        body.get("x1").getAsInt(),
                        body.get("z1").getAsInt(),
                        body.get("x2").getAsInt(),
                        body.get("z2").getAsInt()
                );
                sendJson(ex, 200, preview);
            }
            return;
        }

        sendJson(ex, 404, Map.of("error", "Unknown endpoint: " + method + " " + path));
    }

    private boolean isAuthorized(HttpExchange ex, Map<String, String> query) {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (auth != null && auth.startsWith("Bearer ") && token.equals(auth.substring(7).trim())) {
            return true;
        }
        String qTok = query.get("token");
        if (qTok != null && token.equals(qTok)) {
            return true;
        }
        String cookie = ex.getRequestHeaders().getFirst("Cookie");
        if (cookie != null) {
            for (String part : cookie.split(";")) {
                String p = part.trim();
                if (p.startsWith(COOKIE_NAME + "=") && token.equals(p.substring(COOKIE_NAME.length() + 1))) {
                    return true;
                }
            }
        }
        return false;
    }

    private void serveStatic(HttpExchange ex, String resourcePath) throws IOException {
        try (InputStream in = ForkWorldWebServer.class.getResourceAsStream("/web" + resourcePath)) {
            if (in == null) {
                sendJson(ex, 404, Map.of("error", "Static asset not found: " + resourcePath));
                return;
            }
            byte[] bytes = in.readAllBytes();
            String mime = resourcePath.endsWith(".html") ? "text/html; charset=utf-8"
                    : resourcePath.endsWith(".js") ? "application/javascript; charset=utf-8"
                    : resourcePath.endsWith(".css") ? "text/css; charset=utf-8"
                    : "application/octet-stream";
            sendBytes(ex, 200, mime, bytes);
        }
    }

    private static JsonObject readJsonBody(HttpExchange ex) throws IOException {
        byte[] raw = ex.getRequestBody().readAllBytes();
        if (raw.length == 0) return new JsonObject();
        return GSON.fromJson(new String(raw, StandardCharsets.UTF_8), JsonObject.class);
    }

    private static void sendJson(HttpExchange ex, int status, Object obj) throws IOException {
        byte[] bytes = GSON.toJson(obj).getBytes(StandardCharsets.UTF_8);
        sendBytes(ex, status, "application/json; charset=utf-8", bytes);
    }

    private static void sendBytes(HttpExchange ex, int status, String contentType, byte[] data) throws IOException {
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", contentType);
        h.set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(status, data.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(data);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return Collections.emptyMap();
        Map<String, String> out = new HashMap<>();
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                out.put(k, v);
            }
        }
        return out;
    }

    private static String requireParam(Map<String, String> q, String key) {
        String v = q.get(key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("Missing query parameter: " + key);
        }
        return v;
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.isBlank()) return def;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
