package com.forkworld.web;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.BackupResult;
import com.forkworld.core.model.ChunkDiffEntry;
import com.forkworld.core.model.ChunkHistoryEntry;
import com.forkworld.core.model.ChunkPayload;
import com.forkworld.core.model.ChunkSummary;
import com.forkworld.core.model.GcStats;
import com.forkworld.core.model.RepositoryStats;
import com.forkworld.core.model.RestoreResult;
import com.forkworld.core.model.SnapshotInfo;
import com.forkworld.core.model.TagInfo;
import com.forkworld.core.model.VerifyReport;
import com.forkworld.core.render.ChunkTopDownRenderer;
import com.forkworld.core.render.MaterialScanner;
import com.forkworld.core.render.ModAssetCache;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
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
import com.forkworld.core.render.SurfaceCache;
import com.forkworld.core.render.TerrainDisk;
import com.forkworld.core.render.TerrainPyramid;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.io.ByteArrayOutputStream;
import java.util.zip.GZIPOutputStream;
import java.util.HexFormat;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * Lightweight embedded Web management server using JDK 25 built-in HttpServer.
 * Zero external web framework dependencies; serves REST APIs, on-demand LRU-cached
 * terrain/diff PNG tiles, and an offline-capable HTML5 Canvas 2D SPA.
 */
public final class ForkWorldWebServer implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("ForkWorld-Web");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final String COOKIE_NAME = "forkworld_token";
    private static final Pattern ESM_PATH = Pattern.compile("^/js/[a-z0-9_-]+(?:/[a-z0-9_-]+)?\\.js$");
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final long MAX_CATALOG_BYTES = 32L * 1024 * 1024;
    private static final long MAX_USERCACHE_BYTES = 4L * 1024 * 1024;
    private record CachedNames(Path path, long modifiedMillis, Map<String, String> names) {}
    // Bound concurrent tile buffers and read-only connections independently of HTTP threads.
    private java.util.concurrent.Semaphore tileSlots = new java.util.concurrent.Semaphore(2, true);
    private final ResponseCache responses = new ResponseCache();
    private final java.util.concurrent.atomic.LongAdder requests = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder elapsed = new java.util.concurrent.atomic.LongAdder();

    private final ForkWorldRepository repository;
    private final WebServerBridge bridge;
    private final Path exportDir;
    private final String bindHost;
    private final int requestedPort;
    private final String token;
    private record Terrain(String revision, SurfaceCache cache) {}
    private volatile Terrain terrain;
    private long surfaceBytes;
    private TerrainDisk terrainDisk;
    private int diskMiB = 512;
    private boolean biomeTint = true, waterDepth = true, background = true;
    private java.util.function.BooleanSupplier pauseWarmup = () -> false;
    private Thread warmup;
    private final LinkedHashMap<Object, TerrainPyramid> partialTiles = new LinkedHashMap<>(16, .75f, true);
    private final java.util.concurrent.atomic.LongAdder warmed = new java.util.concurrent.atomic.LongAdder();
    private int tileConcurrency = 2;
    private volatile Map<String, Integer> colors = Map.of();
    private volatile Path serverCatalog;
    private volatile CachedNames cachedUsernames;
    private volatile ModAssetCache assetCache;
    private HttpServer server;

    public ForkWorldWebServer(ForkWorldRepository repository, WebServerBridge bridge,
                              Path exportDir, String bindHost, int port, String configuredToken) {
        this(repository, bridge, exportDir, bindHost, port, configuredToken, new WebTasks());
    }

    public ForkWorldWebServer(ForkWorldRepository repository, WebServerBridge bridge,
                              Path exportDir, String bindHost, int port, String configuredToken, WebTasks tasks) {
        this.tasks = tasks;
        this.repository = repository;
        this.bridge = bridge;
        this.exportDir = exportDir;
        this.bindHost = (bindHost == null || bindHost.isBlank()) ? "127.0.0.1" : bindHost.trim();
        this.requestedPort = port;
        this.token = (configuredToken == null || configuredToken.isBlank()) ? generateToken() : configuredToken.trim();
        configureCache(384);
    }

    public void configureCache(int mib) {
        if (mib < 0) throw new IllegalArgumentException("Negative cache budget");
        repository.setViewCacheMiB(mib - mib / 8);
        surfaceBytes = (long) (mib / 8) << 19;
        responses.configure(surfaceBytes);
        resetTerrain();
    }

    public synchronized void configureTileConcurrency(int count) {
        if (server != null || count < 1 || count > 8) throw new IllegalArgumentException("Invalid tile concurrency");
        tileConcurrency = count;
        tileSlots = new java.util.concurrent.Semaphore(count, true);
    }

    public synchronized void configureTerrain(int mib, boolean precompute, boolean tint, boolean water,
                                              java.util.function.BooleanSupplier paused) {
        if (server != null || mib < 0 || mib > 16384) throw new IllegalArgumentException("Invalid terrain settings");
        diskMiB = mib;
        background = precompute;
        biomeTint = tint;
        waterDepth = water;
        pauseWarmup = paused;
    }

    private void resetTerrain() {
        if (warmup != null) warmup.interrupt();
        synchronized (partialTiles) { partialTiles.clear(); }
        terrain = new Terrain(java.util.UUID.randomUUID().toString(),
                new SurfaceCache(colors, surfaceBytes, terrainDisk, biomeTint, waterDepth));
    }

    public static String generateToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public void attachAssetCache(ModAssetCache cache) {
        this.assetCache = cache;
    }

    public synchronized void reloadAssets() {
        Path palette = repository.dbPath().resolveSibling(MaterialScanner.FILE);
        if (Files.isRegularFile(palette)) {
            try {
                colors = MaterialScanner.read(palette).colors();
                LOGGER.info("Reloaded {} precomputed block colors", colors.size());
            } catch (IOException e) {
                LOGGER.warn("Keeping previous block colors: {}", e.getMessage());
            }
        }
        resetTerrain();
        responses.clear();
    }

    public synchronized void start() throws IOException {
        if (server != null) return;
        Path palette = repository.dbPath().resolveSibling(MaterialScanner.FILE);
        colors = Map.of();
        if (java.nio.file.Files.isRegularFile(palette)) {
            try {
                colors = MaterialScanner.read(palette).colors();
                LOGGER.info("Loaded {} precomputed block colors", colors.size());
            } catch (IOException e) {
                LOGGER.warn("Using built-in block colors: {}", e.getMessage());
            }
        }
        Path db = repository.dbPath();
        terrainDisk = new TerrainDisk(db.resolveSibling(db.getFileName() + ".terrain.db"), diskMiB);
        resetTerrain();
        Path catalog = repository.dbPath().resolveSibling("items-catalog.json");
        serverCatalog = null;
        if (Files.isRegularFile(catalog)) {
            try {
                if (Files.size(catalog) <= MAX_CATALOG_BYTES) {
                    serverCatalog = catalog;
                    LOGGER.info("Serving optional item catalog: {}", catalog);
                } else {
                    LOGGER.warn("Ignoring oversized item catalog (> 32 MiB): {}", catalog);
                }
            } catch (IOException e) {
                LOGGER.warn("Could not inspect item catalog: {}", e.getMessage());
            }
        }
        server = HttpServer.create(new InetSocketAddress(bindHost, requestedPort), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handleRequest);
        server.start();
        LOGGER.info("ForkWorld Web UI listening at http://{}:{}/", bindHost, actualPort());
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

    /** Only scheduled after commit. Never block the backup worker on terrain generation. */
    public synchronized void warmTerrain(long snapshot) {
        if (server == null || !background || terrainDisk == null || !terrainDisk.enabled()) return;
        if (warmup != null) warmup.interrupt();
        Terrain generation = terrain;
        warmup = Thread.ofPlatform().daemon().priority(Thread.MIN_PRIORITY).name("ForkWorld-terrain").start(() -> {
            try {
                while (pauseWarmup.getAsBoolean()) Thread.sleep(500);
                for (var tile : repository.changedTerrainTiles(snapshot)) {
                    Thread.sleep(100);
                    while (pauseWarmup.getAsBoolean() || tileSlots.hasQueuedThreads()
                            || tileSlots.availablePermits() != tileConcurrency) Thread.sleep(250);
                    if (generation != terrain || !generation.cache().disk().enabled()) return;
                    tileSlots.acquire();
                    try {
                        TerrainPyramid.leaf(repository, generation.cache(), snapshot, tile.dimension(),
                                tile.x(), tile.z(), null, true, null);
                        warmed.increment();
                    } finally {
                        tileSlots.release();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException e) {
                if (!Thread.currentThread().isInterrupted()) LOGGER.warn("Terrain warmup stopped: {}", e.getMessage());
            }
        });
    }

    public void clearTileCache() {
        responses.clear();
    }

    @Override
    public synchronized void close() {
        if (server != null) {
            if (warmup != null) warmup.interrupt();
            server.stop(1);
            if (terrainDisk != null) terrainDisk.close();
            synchronized (partialTiles) { partialTiles.clear(); }
            responses.clear();
            repository.setViewCacheMiB(0);
            server = null;
            LOGGER.info("ForkWorld Web UI stopped.");
        }
    }

    private void handleRequest(HttpExchange ex) throws IOException {
        long started = System.nanoTime();
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());

        try {
            // Static UI assets served with cookie bootstrap when ?token=... is present
            if (isStaticAsset(path)) {
                String qTok = query.get("token");
                if (qTok != null && constantTimeEquals(token, qTok)) {
                    ex.getResponseHeaders().add("Set-Cookie",
                            COOKIE_NAME + "=" + token + "; Path=/; HttpOnly; SameSite=Strict");
                }
                serveStatic(ex, path.equals("/") ? "/index.html" : path);
                return;
            }

            if (path.equals("/api/auth") && method.equals("POST")) {
                handleAuth(ex);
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
            requests.increment();
            elapsed.add(System.nanoTime() - started);
            ex.close();
        }
    }

    private final WebTasks tasks;

    private void submit(HttpExchange ex, String action, JsonObject body) throws IOException {
        if (List.of("backup","restore","reset","regenerate").contains(action) && (bridge == null || !bridge.isOnlineServer()))
            throw new IllegalArgumentException("Live server required");
        String message = body.has("message") ? body.get("message").getAsString() : "web-ui";
        boolean full = body.has("full") && body.get("full").getAsBoolean();
        Path root = exportDir == null ? repository.dbPath().getParent().resolve("exports") : exportDir;
        WebTasks.Work work = switch (action) {
            case "backup" -> null; // accepted synchronously by the coordinator
            case "verify" -> () -> {
                var report = repository.verify(body.has("ref") ? body.get("ref").getAsString() : null);
                if (!report.ok()) throw new IOException("Missing: " + report.missingBlobs()
                        + ", corrupt: " + report.corruptBlobs() + " " + report.errors().stream().limit(2).toList());
                return Map.of("checked",report.checkedBlobs());
            };
            case "gc" -> () -> {
                var gc = repository.gc(false);
                responses.clear();
                return gc;
            };
            case "export" -> () -> {
                var target = root.resolve("snapshot-" + java.util.UUID.randomUUID());
                var copy = repository.restore(body.get("ref").getAsString(), target, null, false);
                return Map.of("path",target.toString(),"retained",copy.restoredChunks());
            };
            case "atlas", "compare" -> {
                String dim = body.get("dim").getAsString();
                long from = body.get("from").getAsLong(), to = body.get("to").getAsLong();
                if (action.equals("compare")) yield () -> {
                    var report = repository.previewAtlas(Long.toString(from),Long.toString(to),dim);
                    return new ForkWorldRepository.Atlas(report.base(), report.head(), dim, report.from(),report.to(),
                            report.rows().stream().filter(row -> row[2] != 0).toList());
                };
                yield () -> {
                    java.nio.file.Files.createDirectories(root);
                    var target = root.resolve("atlas-" + java.util.UUID.randomUUID());
                    var copy = repository.policies().export(dim,from,to,target);
                    return Map.of("path",target.toString(),"retained",copy.restoredChunks());
                };
            }
            case "cleanup" -> {
                if (cleanup == null) throw new IllegalArgumentException("未指定清理世界");
                String token = body.get("confirmToken").getAsString();
                String phrase = body.has("phrase") ? body.get("phrase").getAsString() : "";
                yield () -> cleanup.confirm(token,phrase);
            }
            case "restore", "reset", "regenerate" -> {
                String token = body.get("confirmToken").getAsString();
                yield () -> {
                    var result = switch (action) {
                        case "restore" -> bridge.executeChunkRestore(token);
                        case "regenerate" -> bridge.executeRegenerate(token);
                        default -> bridge.executeChunkReset(token);
                    };
                    if (!result.ok()) throw new IOException(result.message());
                    responses.clear();
                    return result;
                };
            }
            case "assets" -> {
                ModAssetCache cache = this.assetCache;
                if (cache == null || !cache.isEnabled()) {
                    throw new IllegalArgumentException("未配置 mods 目录，无法扫描模组资源");
                }
                boolean force = body.has("force") && body.get("force").getAsBoolean();
                int delay = bridge == null ? 15 : bridge.assetsScanDelayMs();
                yield () -> {
                    var result = cache.scan(delay, force);
                    reloadAssets();
                    return result;
                };
            }
            default -> throw new IllegalArgumentException("Unknown action");
        };
        try {
            sendJson(ex,202,tasks.start(action,bridge,message,full,work));
        } catch (IllegalStateException busy) {
            sendJson(ex,409,Map.of("error",busy.getMessage()));
        }
    }

    private CleanupManager cleanup;

    public void enableCleanup(CleanupManager manager) { cleanup = manager; }

    private void cleanupRequest(HttpExchange ex, String method) throws IOException {
        if (cleanup == null) throw new IllegalArgumentException("未指定清理世界");
        if (method.equals("GET")) {
            sendJson(ex,200,cleanup.status());
            return;
        }
        if (!method.equals("POST") || !"1".equals(ex.getRequestHeaders().getFirst("X-ForkWorld-Cleanup")))
            throw new IllegalArgumentException("缺少清理操作标识");
        JsonObject body = readJsonBody(ex);
        if (body.has("cancel")) {
            cleanup.cancel(body.get("cancel").getAsString());
            sendJson(ex,200,Map.of("cancelled",true));
            return;
        }
        for (String key : List.of("dim","x1","z1","x2","z2","entities","poi","delayMs"))
            if (!body.has(key) || !body.get(key).isJsonPrimitive()) throw new IllegalArgumentException("缺少参数 " + key);
        if (bridge != null && Boolean.TRUE.equals(bridge.getLiveServerStatus().get("busy"))) {
            sendJson(ex,409,Map.of("error","备份运行中，请稍后再预览"));
            return;
        }
        if (!inspection.tryAcquire()) {
            sendJson(ex,429,Map.of("error","正在检查其他数据"));
            return;
        }
        Object result;
        try {
            result = cleanup.preview(GSON.fromJson(body,com.forkworld.core.anvil.RegionCleanup.Selection.class),
                    body.has("release") && body.get("release").getAsBoolean());
        } finally { inspection.release(); }
        sendJson(ex,200,result);
    }

    private PlayerRecovery recovery;

    public void enablePlayerRecovery(PlayerRecovery recovery) {
        if (server != null) throw new IllegalStateException("请在面板启动前指定世界");
        this.recovery = recovery;
    }

    private void recover(HttpExchange ex) throws IOException {
        if (recovery == null || !"1".equals(ex.getRequestHeaders().getFirst("X-ForkWorld-Player")))
            throw new IllegalArgumentException("玩家恢复未启用或缺少请求标识");
        ex.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!inspection.tryAcquire()) {
            sendJson(ex, 429, Map.of("error", "正在读取其他快照，请稍后再试"));
            return;
        }
        Object result;
        try {
            byte[] raw = ex.getRequestBody().readNBytes(8193);
            if (raw.length > 8192) throw new IllegalArgumentException("恢复请求过大");
            var body = GSON.fromJson(new String(raw, StandardCharsets.UTF_8), JsonObject.class);
            if (body == null) throw new IllegalArgumentException("缺少恢复参数");
            if (body.has("cancel")) {
                recovery.cancel(body.get("cancel").getAsString());
                result = Map.of("cancelled", true);
            } else if (body.has("token")) {
                result = recovery.confirm(body.get("token").getAsString());
            } else {
                var request = GSON.fromJson(body, PlayerRecovery.Request.class);
                if (bridge != null && bridge.onlinePlayers().containsKey(request.uuid()))
                    throw new IllegalArgumentException("请让玩家先退出游戏并等待在线名单更新");
                result = recovery.preview(request);
            }
        } finally {
            inspection.release();
        }
        sendJson(ex, 200, result);
    }

    private long lastStructureRead;

    private void structureRequest(HttpExchange ex, String method, Map<String,String> q) throws IOException {
        boolean backfill = method.equals("POST");
        if (backfill && !"1".equals(ex.getRequestHeaders().getFirst("X-ForkWorld-Structures")))
            throw new IllegalArgumentException("补查需手动确认");
        String dim = requireParam(q,"dim");
        if (dim.length() > 200 || !dim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
            throw new IllegalArgumentException("无效维度");
        if (tasks.running() || (bridge != null && Boolean.TRUE.equals(bridge.getLiveServerStatus().get("busy")))
                || !inspection.tryAcquire()) {
            sendJson(ex,429,Map.of("error","备份或检查进行中，请稍后再试"));
            return;
        }
        Object result;
        try {
            String ref = requireParam(q,"ref");
            if (backfill) {
                long now = System.nanoTime();
                if (lastStructureRead != 0 && now - lastStructureRead < 2_000_000_000L) {
                    sendJson(ex,429,Map.of("error","请间隔两秒再补查"));
                    return;
                }
                lastStructureRead = now;
                result = repository.checkStructures(ref,dim,Integer.parseInt(requireParam(q,"x1")),
                        Integer.parseInt(requireParam(q,"z1")),Integer.parseInt(requireParam(q,"x2")),
                        Integer.parseInt(requireParam(q,"z2")));
            } else {
                if (q.containsKey("predict")) {
                    int x = Integer.parseInt(requireParam(q,"x")), z = Integer.parseInt(requireParam(q,"z"));
                    if (bridge == null || Math.abs((long)x) >= 30000000 || Math.abs((long)z) >= 30000000)
                        throw new IllegalArgumentException("仅在线地图支持预测，请检查地图中心");
                    sendJson(ex,200,bridge.predict(dim,requireParam(q,"predict"),x,z));
                    return;
                }
                long cursor = Long.parseLong(q.getOrDefault("cursor","0"));
                var page = repository.structures(ref,dim,cursor);
                result = Map.of("starts",page.starts(),"next",page.next(),
                        "types",bridge == null ? List.of() : bridge.predictionTypes(dim),
                        "landmarks",bridge == null ? List.of() : bridge.landmarks(dim));
            }
        } finally { inspection.release(); }
        sendJson(ex,200,result);
    }

    private final java.util.concurrent.Semaphore inspection = new java.util.concurrent.Semaphore(1);

    private void inspect(HttpExchange ex, String path, Map<String,String> q) throws IOException {
        ex.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!inspection.tryAcquire()) {
            sendJson(ex, 429, Map.of("error", "正在读取其他快照，请稍后再试"));
            return;
        }
        boolean download = path.equals("/api/players/export");
        byte[] result;
        try {
            var reader = new com.forkworld.core.engine.SnapshotInspector(repository.dbPath());
            String ref = requireParam(q, "ref");
            if (path.equals("/api/players/position")) {
                var file = reader.playerUnlessUnchanged(Long.parseLong(ref), requireParam(q, "uuid"), q.get("previous"));
                result = jsonBytes(file.data() == null ? Map.of("unchanged", true) :
                        Map.of("hash", file.hash(), "point", PlayerPreview.position(file.data())));
            } else if (path.equals("/api/environment")) {
                if ("live".equals(ref) && bridge == null) throw new IllegalArgumentException("离线仓库没有运行环境");
                result = jsonBytes("live".equals(ref) ? bridge.currentEnvironment() : reader.environment(Long.parseLong(ref)));
            } else if (download || q.containsKey("uuid")) {
                String uuid = requireParam(q, "uuid");
                byte[] file = reader.playerData(Long.parseLong(ref), uuid);
                if (download) {
                    ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=" + uuid + ".dat");
                    result = file;
                } else result = jsonBytes(PlayerPreview.profile(file, reader, Long.parseLong(ref)));
            } else {
                result = jsonBytes(Map.of("players", reader.players(Long.parseLong(ref)),
                        "recovery", recovery == null ? Map.of("mode", "disabled") : recovery.status(),
                        "online", bridge == null ? Map.of() : bridge.onlinePlayers(),
                        "knownNames", loadKnownPlayerNames()));
            }
        } finally {
            inspection.release();
        }
        if (download) sendBytes(ex, 200, "application/octet-stream", result);
        else sendJsonBytes(ex, result);
    }

    private void handleApi(HttpExchange ex, String method, String path, Map<String, String> q) throws IOException {
        if (path.equals("/api/cleanup")) {
            cleanupRequest(ex,method);
            return;
        }
        if (method.equals("POST") && path.equals("/api/players/recover")) {
            recover(ex);
            return;
        }
        if (method.equals("GET") && (path.equals("/api/players/position") || path.equals("/api/environment") || path.equals("/api/players")
                || path.equals("/api/players/export"))) {
            inspect(ex, path, q);
            return;
        }
        if (path.equals("/api/backup-policy")) {
            ex.getResponseHeaders().set("Cache-Control", "private, no-store");
            if (bridge == null || bridge.backupPolicy() == null) {
                sendJson(ex, 409, Map.of("error","仅在线服务端支持备份策略"));
                return;
            }
            if ("POST".equals(method)) {
                if (!"1".equals(ex.getRequestHeaders().getFirst("X-ForkWorld-Policy")))
                    throw new IllegalArgumentException("缺少策略请求标识");
                byte[] body = ex.getRequestBody().readNBytes(4097);
                if (body.length > 4096) throw new IllegalArgumentException("策略请求过大");
                var change = PolicyChange.parse(new String(body, StandardCharsets.UTF_8));
                bridge.updateBackupPolicy(change.expected(), change.next());
            } else if (!"GET".equals(method)) {
                sendJson(ex, 405, Map.of("error","不支持该方法"));
                return;
            }
            sendJson(ex, 200, Map.of("policy", bridge.backupPolicy(), "maintenance", bridge.maintenanceState(),
                    "branchCap", bridge.branchCap()));
            return;
        }
        if (path.equals("/api/tasks") && method.equals("GET")) {
            sendJson(ex,200,q.containsKey("analysis") ? tasks.analysis(q.get("analysis")) :
                    q.containsKey("id") ? tasks.task(q.get("id")) : tasks.list());
            return;
        }
        if (path.equals("/api/tasks") && method.equals("POST")) {
            if (!"1".equals(ex.getRequestHeaders().getFirst("X-ForkWorld-Task")))
                throw new IllegalArgumentException("Missing task header");
            JsonObject body = readJsonBody(ex);
            submit(ex,body.get("action").getAsString(),body);
            return;
        }
        if (path.startsWith("/api/atlas/")) {
            var policies=repository.policies();
            String dim=requireParam(q,"dim");
            if (method.equals("GET") && path.equals("/api/atlas/layers")) {
                sendJson(ex,200,Map.of("rules",policies.rules(dim),"activity",policies.activity(dim)));
                return;
            }
            if (method.equals("GET") && path.equals("/api/atlas/compare")) {
                var report=repository.previewAtlas(requireParam(q,"from"),requireParam(q,"to"),dim);
                if ("1".equals(q.get("sparse"))) {
                    // Only elide unchanged rows from the display response. Export uses the complete scan.
                    report = new ForkWorldRepository.Atlas(report.base(), report.head(), report.dimension(),
                            report.from(), report.to(), report.rows().stream().filter(row -> row[2] != 0).toList());
                }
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
        if ("GET".equals(method) && path.equals("/api/assets/names")) {
            ModAssetCache cache = this.assetCache;
            if (cache == null) {
                sendJsonBytes(ex, "{\"revision\":\"\",\"names\":{},\"dimensions\":{},\"entities\":{},\"components\":{},\"iconIds\":[]}"
                        .getBytes(StandardCharsets.UTF_8));
                return;
            }
            ex.getResponseHeaders().set("Cache-Control", "private, max-age=60");
            sendJsonBytes(ex, cache.readNamesJson());
            return;
        }

        if ("GET".equals(method) && path.equals("/api/assets/icon")) {
            ModAssetCache cache = this.assetCache;
            if (cache == null) {
                sendJson(ex, 404, Map.of("error", "Asset cache not configured"));
                return;
            }
            String id = requireParam(q, "id");
            byte[] png = cache.readIconPng(id);
            if (png == null) {
                sendJson(ex, 404, Map.of("error", "Icon not found"));
                return;
            }
            String rev = q.get("v");
            ex.getResponseHeaders().set("Cache-Control",
                    rev != null && !rev.isBlank() ? "private, max-age=31536000, immutable" : "private, max-age=300");
            sendBytes(ex, 200, "image/png", png);
            return;
        }

        if ("POST".equals(method) && path.equals("/api/assets/upload")) {
            if (!"1".equals(ex.getRequestHeaders().getFirst("X-ForkWorld-Assets"))) {
                throw new IllegalArgumentException("Missing asset request header");
            }
            ModAssetCache cache = this.assetCache;
            if (cache == null) {
                sendJson(ex, 409, Map.of("error", "Asset cache not configured"));
                return;
            }
            byte[] raw = ex.getRequestBody().readNBytes((32 << 20) + 1);
            if (raw.length > (32 << 20)) {
                sendJson(ex, 413, Map.of("error", "上传文件超过 32 MiB 上限"));
                return;
            }
            sendJson(ex, 200, cache.importCustomCatalog(raw));
            return;
        }

        if ("DELETE".equals(method) && path.equals("/api/assets/custom")) {
            if (!"1".equals(ex.getRequestHeaders().getFirst("X-ForkWorld-Assets"))) {
                throw new IllegalArgumentException("Missing asset request header");
            }
            ModAssetCache cache = this.assetCache;
            if (cache == null) {
                sendJson(ex, 409, Map.of("error", "Asset cache not configured"));
                return;
            }
            sendJson(ex, 200, cache.clearCustomCatalog());
            return;
        }

        if ("GET".equals(method) && path.equals("/api/catalog")) {
            Path catalog = serverCatalog;
            if (catalog == null || !Files.isRegularFile(catalog)) {
                sendJson(ex, 404, Map.of("error", "Server catalog not configured"));
                return;
            }
            if (Files.size(catalog) > MAX_CATALOG_BYTES) {
                sendJson(ex, 413, Map.of("error", "Server catalog exceeds 32 MiB limit"));
                return;
            }
            ex.getResponseHeaders().set("Cache-Control", "private, max-age=300");
            sendJsonBytes(ex, Files.readAllBytes(catalog));
            return;
        }

        if ("GET".equals(method) && path.equals("/api/status")) {
            RepositoryStats stats = repository.stats();
            Map<String, Object> out = new LinkedHashMap<>();
            if (cleanup != null) out.put("cleanup",cleanup.status());
            out.put("onlineServer", bridge != null && bridge.isOnlineServer());
            out.put("repoPath", repository.dbPath().toString());
            out.put("stats", stats);
            out.put("materialColors", colors.size());
            out.put("terrainRevision", terrain.revision());
            out.put("tileConcurrency", tileConcurrency);
            out.put("terrainWarmed", warmed.sum());
            out.put("hasServerCatalog", serverCatalog != null && Files.isRegularFile(serverCatalog));
            out.put("autoScanOnModChange", bridge != null && bridge.assetsAutoScanEnabled());
            ModAssetCache cache = this.assetCache;
            out.put("assets", cache != null ? cache.status()
                    : new ModAssetCache.Status(false, false, "", 0L, 0, 0, 0, 0, 0, 0, colors.size(), 0, 0));
            out.put("webPerformance", Map.of("requests", requests.sum(),
                    "elapsedMillis", elapsed.sum() / 1_000_000, "cache", responses.stats(), "surfaces", terrain.cache().stats()));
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
            int limit = Math.max(1, Math.min(2000, parseInt(q.get("limit"), 100)));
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
            String from = stableId(a), to = stableId(b);
            sendJsonBytes(ex, responses.get(List.of("diff", from, to),
                    () -> jsonBytes(repository.diff(from, to))));
            return;
        }

        if (path.equals("/api/map/locator") && bridge != null) {
            if ("GET".equals(method)) {
                sendJson(ex,200,bridge.locateTypes());
                return;
            }
            if ("POST".equals(method) && "1".equals(ex.getRequestHeaders().getFirst("X-ForkWorld-Locate"))) {
                sendJson(ex,200,bridge.locate(requireParam(q,"dim"),requireParam(q,"id"),
                        Integer.parseInt(requireParam(q,"x")),Integer.parseInt(requireParam(q,"z"))));
                return;
            }
            throw new IllegalArgumentException("请从地图发起独立查询");
        }

        if (path.equals("/api/map/structures") && ("GET".equals(method) || "POST".equals(method))) {
            structureRequest(ex, method, q);
            return;
        }

        if ("GET".equals(method) && path.equals("/api/map/dimensions")) {
            String ref = requireParam(q, "ref");
            String id = stableId(ref);
            sendJsonBytes(ex, responses.get(List.of("dimensions", id),
                    () -> jsonBytes(repository.listDimensions(id))));
            return;
        }

        if ("GET".equals(method) && path.equals("/api/map/chunks")) {
            String ref = requireParam(q, "ref");
            String dim = requireParam(q, "dim");
            String compare = q.get("compare");
            String first = stableId(ref);
            String second = compare == null || compare.isBlank() ? "" : stableId(compare);
            var key = List.of("chunks", first, second, dim, ref, compare == null ? "" : compare);
            byte[] json = responses.get(key, () -> {
                if (compare != null && !compare.isBlank() && !compare.equals(ref)) {
                    List<ChunkDiffEntry> entries = repository.diffDimensionChunks(first, second, dim);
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
                    return jsonBytes(Map.of("mode", "diff", "ref", ref, "compare", compare, "dim", dim, "chunks", compact));
                } else {
                    List<ChunkSummary> list = repository.listRegionChunks(first, dim);
                    List<int[]> compact = new ArrayList<>(list.size());
                    for (ChunkSummary c : list) {
                        compact.add(new int[]{c.chunkX(), c.chunkZ(), c.rawSize(), c.timestamp(), 0});
                    }
                    return jsonBytes(Map.of("mode", "single", "ref", ref, "dim", dim, "chunks", compact));
                }
            });
            sendJsonBytes(ex, json);
            return;
        }

        if ("GET".equals(method) && path.equals("/api/map/tile")) {
            String ref = requireParam(q, "ref");
            String dim = requireParam(q, "dim");
            int tx = Integer.parseInt(requireParam(q, "tx"));
            int tz = Integer.parseInt(requireParam(q, "tz"));
            String compare = q.get("compare");
            Terrain generation = terrain;

            String first = stableId(ref);
            String second = compare == null || compare.isBlank() ? "" : stableId(compare);
            int level = Integer.parseInt(q.getOrDefault("lod", "0"));
            Integer ceiling = q.containsKey("y") ? Integer.valueOf(q.get("y")) : null;
            if (ceiling != null && (ceiling < -2048 || ceiling > 2047))
                throw new IllegalArgumentException("Y outside section range");
            if (level != 0 && !second.isEmpty()) throw new IllegalArgumentException("Use client-side diff for LOD");
            var key = List.of("tile", generation.revision(), first, second, dim, tx, tz, level, String.valueOf(ceiling));
            byte[] png;
            try {
                png = responses.get(key, () -> renderTile(generation, key, first, second, dim, tx, tz, level, ceiling));
            } catch (PartialTile partial) {
                ex.getResponseHeaders().set("Cache-Control", "private, no-store");
                sendBytes(ex, 202, "image/png", partial.preview);
                return;
            }
            // Never retain mutable branch names, legacy requests or mismatched palette generations.
            if (first.equals(ref) && second.isEmpty() && generation.revision().equals(q.get("rev"))) {
                ex.getResponseHeaders().set("Cache-Control", "private, max-age=31536000, immutable");
                ex.getResponseHeaders().add("Vary", "Cookie, Authorization");
            } else {
                ex.getResponseHeaders().set("Cache-Control", "private, no-store");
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
            byte[] png = ChunkTopDownRenderer.renderSingleChunkPng(payload.get().rawNbt(), dim.equals("minecraft:the_nether"), colors);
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
            responses.clear();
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
            submit(ex,"backup",body);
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
                responses.clear();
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

        if ("POST".equals(method) && path.equals("/api/actions/chunk-regenerate")) {
            if (bridge == null || !bridge.isOnlineServer()) throw new IllegalArgumentException("需要在线服务端");
            var body = readJsonBody(ex);
            sendJson(ex,200,bridge.previewRegenerate(body.get("dim").getAsString(),
                    body.get("x1").getAsInt(),body.get("z1").getAsInt(),
                    body.get("x2").getAsInt(),body.get("z2").getAsInt()));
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
                responses.clear();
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

    private static boolean isStaticAsset(String path) {
        if (path == null || path.contains("..")) return false;
        return path.equals("/") || path.equals("/index.html") || path.equals("/names.js")
                || path.equals("/style.css") || ESM_PATH.matcher(path).matches();
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private void handleAuth(HttpExchange ex) throws IOException {
        byte[] raw = ex.getRequestBody().readNBytes(513);
        if (raw.length > 512) {
            sendJson(ex, 400, Map.of("error", "认证请求过大"));
            return;
        }
        String supplied = "";
        try {
            JsonObject body = GSON.fromJson(new String(raw, StandardCharsets.UTF_8), JsonObject.class);
            if (body != null && body.has("token") && body.get("token").isJsonPrimitive()) {
                supplied = body.get("token").getAsString().trim();
            }
        } catch (RuntimeException e) {
            sendJson(ex, 400, Map.of("error", "认证请求格式错误"));
            return;
        }
        if (constantTimeEquals(token, supplied)) {
            ex.getResponseHeaders().add("Set-Cookie",
                    COOKIE_NAME + "=" + token + "; Path=/; HttpOnly; SameSite=Strict");
            sendJson(ex, 200, Map.of("ok", true));
        } else {
            sendJson(ex, 401, Map.of("error", "访问令牌无效"));
        }
    }

    private Map<String, String> loadKnownPlayerNames() {
        Path repoParent = repository.dbPath().toAbsolutePath().normalize().getParent();
        if (repoParent == null) return Map.of();
        Path[] candidates = repoParent.getParent() == null
                ? new Path[]{repoParent.resolve("usercache.json")}
                : new Path[]{repoParent.getParent().resolve("usercache.json"), repoParent.resolve("usercache.json")};
        Path found = null;
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) {
                found = candidate;
                break;
            }
        }
        if (found == null) return Map.of();
        try {
            long size = Files.size(found);
            if (size <= 0 || size > MAX_USERCACHE_BYTES) return Map.of();
            long modified = Files.getLastModifiedTime(found).toMillis();
            CachedNames cached = cachedUsernames;
            if (cached != null && cached.path.equals(found) && cached.modifiedMillis == modified) {
                return cached.names;
            }
            String text = Files.readString(found, StandardCharsets.UTF_8);
            JsonArray arr = GSON.fromJson(text, JsonArray.class);
            if (arr == null) return Map.of();
            Map<String, String> map = new LinkedHashMap<>();
            for (JsonElement el : arr) {
                if (!el.isJsonObject()) continue;
                JsonObject obj = el.getAsJsonObject();
                if (!obj.has("uuid") || !obj.has("name")) continue;
                String uuid = obj.get("uuid").getAsString().trim();
                String name = obj.get("name").getAsString().trim();
                if (uuid.length() == 36 && UUID_PATTERN.matcher(uuid).matches()
                        && !name.isEmpty() && name.length() <= 64) {
                    map.putIfAbsent(uuid.toLowerCase(Locale.ROOT), name);
                }
            }
            Map<String, String> immutable = Collections.unmodifiableMap(map);
            cachedUsernames = new CachedNames(found, modified, immutable);
            return immutable;
        } catch (IOException | RuntimeException e) {
            return Map.of();
        }
    }

    private boolean isAuthorized(HttpExchange ex, Map<String, String> query) {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (auth != null && auth.startsWith("Bearer ") && constantTimeEquals(token, auth.substring(7).trim())) {
            return true;
        }
        String qTok = query.get("token");
        if (qTok != null && constantTimeEquals(token, qTok)) {
            return true;
        }
        String cookie = ex.getRequestHeaders().getFirst("Cookie");
        if (cookie != null) {
            for (String part : cookie.split(";")) {
                String p = part.trim();
                if (p.startsWith(COOKIE_NAME + "=") && constantTimeEquals(token, p.substring(COOKIE_NAME.length() + 1))) {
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
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            sendBytes(ex, 200, mime, bytes);
        }
    }

    private static JsonObject readJsonBody(HttpExchange ex) throws IOException {
        byte[] raw = ex.getRequestBody().readAllBytes();
        if (raw.length == 0) return new JsonObject();
        return GSON.fromJson(new String(raw, StandardCharsets.UTF_8), JsonObject.class);
    }

    // Resolve movable branch/tag names before cache lookup. Deleted snapshots must still fail.
    // A partial image must never enter the completed response cache (including joined requests).
    private static final class PartialTile extends IOException {
        final byte[] preview;
        PartialTile(byte[] preview) { this.preview = preview; }
    }

    private byte[] renderTile(Terrain generation, Object key, String first, String second, String dim,
                              int tx, int tz, int level, Integer ceiling) throws IOException {
        try {
            tileSlots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Tile request interrupted", e);
        }
        try {
            TerrainPyramid tile;
            synchronized (partialTiles) { tile = partialTiles.remove(key); }
            if (tile == null) tile = new TerrainPyramid(Long.parseLong(first), dim, tx, tz, level, ceiling);
            var overlay = second.isEmpty() || second.equals(first) ? null
                    : repository.tileChanges(first, second, dim, tx, tz);
            // Keep the original single-response contract for legacy 1:1 callers.
            boolean done = tile.advance(repository, generation.cache(), overlay, level == 0 ? Long.MAX_VALUE : 180_000_000L);
            if (!done) {
                // Stop after this batch if the client pans away. At most 32 images plus one unfinished leaf per image.
                synchronized (partialTiles) {
                    if (generation == terrain) partialTiles.put(key, tile);
                    while (partialTiles.size() > 32) partialTiles.pollFirstEntry();
                }
                throw new PartialTile(tile.png());
            }
            return tile.png();
        } finally {
            tileSlots.release();
        }
    }

    private String stableId(String ref) throws IOException {
        return Long.toString(repository.resolveSnapshotInfo(ref).id());
    }

    private static byte[] jsonBytes(Object obj) {
        return GSON.toJson(obj).getBytes(StandardCharsets.UTF_8);
    }

    static boolean acceptsGzip(String header) {
        if (header == null) return false;
        for (String coding : header.split(",")) {
            String[] parts = coding.trim().split(";");
            if (!parts[0].trim().equalsIgnoreCase("gzip")) continue;
            for (int i = 1; i < parts.length; i++) {
                String param = parts[i].trim();
                if (param.regionMatches(true, 0, "q=", 0, 2)) {
                    try {
                        double q = Double.parseDouble(param.substring(2));
                        return q > 0 && q <= 1;
                    } catch (NumberFormatException invalid) { return false; }
                }
            }
            return true;
        }
        return false;
    }

    private static void sendJson(HttpExchange ex, int status, Object obj) throws IOException {
        if (status == 200) sendJsonBytes(ex, jsonBytes(obj));
        else sendBytes(ex, status, "application/json; charset=utf-8", jsonBytes(obj));
    }

    private static void sendJsonBytes(HttpExchange ex, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Vary", "Accept-Encoding");
        if (bytes.length >= 1024 && acceptsGzip(ex.getRequestHeaders().getFirst("Accept-Encoding"))) {
            var out = new ByteArrayOutputStream();
            try (var gzip = new GZIPOutputStream(out) {
                { def.setLevel(java.util.zip.Deflater.BEST_SPEED); }
            }) {
                gzip.write(bytes);
            }
            bytes = out.toByteArray();
            ex.getResponseHeaders().set("Content-Encoding", "gzip");
        }
        sendBytes(ex, 200, "application/json; charset=utf-8", bytes);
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
