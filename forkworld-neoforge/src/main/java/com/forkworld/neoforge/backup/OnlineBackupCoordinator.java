package com.forkworld.neoforge.backup;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.BackupOptions;
import com.forkworld.core.model.BackupResult;
import com.forkworld.core.model.BranchInfo;
import com.forkworld.core.model.DiffResult;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.model.GcStats;
import com.forkworld.core.model.RepositoryStats;
import com.forkworld.core.model.RestoreResult;
import com.forkworld.core.model.RetentionPolicy;
import com.forkworld.core.model.SnapshotInfo;
import com.forkworld.core.model.TagInfo;
import com.forkworld.core.model.VerifyReport;
import com.forkworld.core.scanner.DirtyHint;
import com.forkworld.core.scanner.WorldLayoutScanner;
import com.forkworld.neoforge.config.ForkWorldConfig;
import com.forkworld.neoforge.locate.Locator;
import com.forkworld.neoforge.config.BackupSettings;
import com.forkworld.core.model.BackupPolicy;
import com.forkworld.core.engine.ExitBackup;
import com.forkworld.neoforge.hot.HotChunkService;
import com.forkworld.web.ForkWorldWebServer;
import com.forkworld.web.WebServerBridge;
import com.forkworld.web.PlayerRecovery;
import com.forkworld.web.WebTasks;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Coordinates online consistency-barrier backups and async repository operations
 * without stalling the Minecraft server tick thread.
 */
public final class OnlineBackupCoordinator {
    private static final Logger LOGGER = LoggerFactory.getLogger("ForkWorld");
    private static final long MAX_PRECAPTURE_BYTES = 32L * 1024L * 1024L;

    private WebTasks webTasks;
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final AtomicReference<String> activeBranch = new AtomicReference<>("main");
    private final AtomicReference<String> lastSummary = new AtomicReference<>("none");
    private final AtomicLong lastBackupMillis = new AtomicLong(0);

    private MinecraftServer server;
    private Path worldDir;
    private Path repoPath;
    private Path exportDir;
    private ForkWorldRepository repository;
    private ExecutorService worker;
    private HotChunkService hotChunkService;
    private ForkWorldWebServer webServer;
    private PlayerRecovery playerRecovery;
    private com.forkworld.core.render.ModAssetCache assetCache;
    private volatile boolean assetScanDue;
    private com.forkworld.web.CleanupManager cleanup;
    private long tickCounter = 0;
    private ExitBackup exits = new ExitBackup();
    private volatile boolean empty, stopping, maintenanceDue, gcDue;
    private volatile String maintenanceState = "暂无待处理任务";

    public synchronized void start(MinecraftServer server) {
        this.server = server;
        this.worldDir = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        Path serverRoot = server.getServerDirectory().toAbsolutePath().normalize();

        Path configuredRepo = Path.of(ForkWorldConfig.REPO_PATH.get());
        this.repoPath = configuredRepo.isAbsolute() ? configuredRepo : serverRoot.resolve(configuredRepo).normalize();

        Path configuredExport = Path.of(ForkWorldConfig.EXPORT_DIRECTORY.get());
        this.exportDir = configuredExport.isAbsolute() ? configuredExport : serverRoot.resolve(configuredExport).normalize();

        this.activeBranch.set(ForkWorldConfig.DEFAULT_BRANCH.get());
        this.tickCounter = 0;
        exits = new ExitBackup();
        empty = false;
        stopping = maintenanceDue = gcDue = false;
        maintenanceState = "暂无待处理任务";
        DirtyRegionTracker.getInstance().setEnabled(ForkWorldConfig.USE_MIXIN_DIRTY_TRACKING.get());

        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "forkworld-backup-worker");
            t.setDaemon(true);
            return t;
        });

        try {
            webTasks = new WebTasks();
            this.repository = ForkWorldRepository.open(this.repoPath);
            boolean hasBase = this.repository.hasAnyCommittedSnapshot(activeBranch.get());
            DirtyRegionTracker.getInstance().setHasBaseline(hasBase);
            this.hotChunkService = new HotChunkService(() -> this.repository, this::runBlockingBackup);
            LOGGER.info("ForkWorld initialized: world={}, repo={}, branch={}, hasBaseline={}, mixinTracking={}",
                    worldDir, repoPath, activeBranch.get(), hasBase, DirtyRegionTracker.getInstance().isEnabled());

            cleanup = null;
            try {
                cleanup = new com.forkworld.web.CleanupManager(repository,worldDir,
                        serverRoot.resolve(ForkWorldConfig.CLEANUP_BACKUPS.get()).normalize(),true);
            } catch (IOException e) {
                LOGGER.warn("Region cleanup unavailable: {}",e.getMessage());
            }
            playerRecovery = null;
            try {
                playerRecovery = new PlayerRecovery(repoPath, worldDir, ModEnvironmentCollector.collect());
                playerRecovery.onStarting();
            } catch (IOException | RuntimeException e) {
                LOGGER.warn("Player recovery skipped: {}", e.getMessage());
            }
            this.assetCache = new com.forkworld.core.render.ModAssetCache(
                    repoPath.getParent().resolve("asset-cache"),
                    repoPath.resolveSibling(com.forkworld.core.render.MaterialScanner.FILE),
                    serverRoot.resolve("mods"));
            var assetStatus = this.assetCache.status();
            if (assetStatus.enabled() && assetStatus.stale()) {
                if (ForkWorldConfig.ASSETS_AUTO_SCAN_ON_MOD_CHANGE.get()) {
                    if (ForkWorldConfig.ASSETS_SCAN_ONLY_WHEN_IDLE.get()) {
                        assetScanDue = true;
                        LOGGER.info("ForkWorld mod assets changed; auto-scan queued for when server is idle.");
                    } else {
                        triggerAssetScan(server, false, msg -> LOGGER.info("{}", msg.getString()));
                    }
                } else {
                    LOGGER.info("ForkWorld mod assets changed; run '/forkworld assets scan' or trigger from Web UI to refresh.");
                }
            }
            if (ForkWorldConfig.WEB_ENABLED.get()) {
                startWebServer();
            }
        } catch (IOException e) {
            LOGGER.error("Failed to open ForkWorld repository at {}", repoPath, e);
            this.repository = null;
        }
    }

    public synchronized String startWebServer() throws IOException {
        if (repository == null) {
            throw new IOException("Repository is not initialized");
        }
        if (webServer != null && webServer.isRunning()) {
            return webServer.accessUrl();
        }
        String tok = resolveWebToken();
        var environment = ModEnvironmentCollector.collect();
        var catalog = new StructureCatalog(server);
        WebServerBridge bridge = new WebServerBridge() {
            @Override public Map<String,java.util.Set<String>> locateTypes() {
                return Locator.ENABLED ? catalog.registered() : Map.of();
            }
            @Override public Object locate(String dim,String id,int x,int z) {
                if (!catalog.registered().getOrDefault(dim,java.util.Set.of()).contains(id))
                    throw new IllegalArgumentException("该维度没有此结构");
                return Locator.submit(new Locator.Query(dim,id,x,z)).join();
            }
            @Override public java.util.List<Landmark> landmarks(String dim) { return catalog.landmarks(dim); }
            @Override public java.util.Set<String> predictionTypes(String dim) { return catalog.types(dim); }
            @Override public java.util.List<Landmark> predict(String dim, String id, int x, int z) {
                return catalog.candidates(dim,id,x,z);
            }
            @Override public BackupPolicy backupPolicy() { return BackupSettings.current(); }
            @Override public BackupPolicy updateBackupPolicy(BackupPolicy expected, BackupPolicy next) {
                if (stopping) throw new IllegalStateException("服务器正在停止");
                return BackupSettings.change(expected, next);
            }
            @Override public String maintenanceState() { return maintenanceState; }
            @Override public int branchCap() { return ForkWorldConfig.MAX_SNAPSHOTS_PER_BRANCH.get(); }
            @Override public boolean assetsAutoScanEnabled() { return ForkWorldConfig.ASSETS_AUTO_SCAN_ON_MOD_CHANGE.get(); }
            @Override public int assetsScanDelayMs() { return ForkWorldConfig.ASSETS_SCAN_DELAY_MS.get(); }
            @Override public boolean assetsScanOnlyWhenIdle() { return ForkWorldConfig.ASSETS_SCAN_ONLY_WHEN_IDLE.get(); }
            @Override public EnvironmentManifest currentEnvironment() { return environment; }
            @Override public Map<String,String> onlinePlayers() { return playerNames; }

            @Override
            public boolean isOnlineServer() {
                return server != null;
            }

            @Override
            public Map<String, Object> getLiveServerStatus() {
                DirtyRegionTracker t = DirtyRegionTracker.getInstance();
                Map<String, Object> m = new HashMap<>();
                m.put("activeBranch", activeBranch.get());
                m.put("atlasAutoExport", ForkWorldConfig.ATLAS_AUTO_EXPORT.get());
                m.put("busy", busy.get());
                m.put("dirtyChunks", t.pendingDirtyChunks());
                m.put("dirtyRegions", t.pendingDirtyRegions());
                m.put("totalEvents", t.totalMarkedEvents());
                m.put("lastSummary", lastSummary.get());
                m.put("playersOnline", server == null ? 0 : server.getPlayerCount());
                return m;
            }

            @Override
            public CompletableFuture<Long> triggerBackup(String message, boolean fullScan, Consumer<String> phase) {
                if (server == null) throw new IllegalStateException("Server unavailable");
                return startBackup(server, "web", message, fullScan, msg -> LOGGER.info("{}", msg.getString()), phase);
            }

            @Override
            public HotOpPreview previewChunkRestore(String ref, String dimension, int x1, int z1, int x2, int z2) {
                try {
                    return hotChunkService.previewRestore(server, ref, dimension, x1, z1, x2, z2);
                } catch (IOException e) {
                    throw new RuntimeException(e.getMessage(), e);
                }
            }

            @Override
            public HotOpResult executeChunkRestore(String confirmToken) {
                try {
                    return hotChunkService.executeByToken(server, confirmToken, "restore");
                } catch (Exception e) {
                    throw new RuntimeException(e.getMessage(), e);
                }
            }

            @Override
            public HotOpPreview previewChunkReset(String dimension, int x1, int z1, int x2, int z2) {
                try {
                    return hotChunkService.previewReset(server, dimension, x1, z1, x2, z2);
                } catch (IOException e) {
                    throw new RuntimeException(e.getMessage(), e);
                }
            }

            @Override
            public HotOpPreview previewRegenerate(String dim,int x1,int z1,int x2,int z2) {
                try { return hotChunkService.previewRegenerate(server,dim,x1,z1,x2,z2); }
                catch (IOException e) { throw new IllegalArgumentException(e.getMessage(),e); }
            }

            @Override
            public HotOpResult executeRegenerate(String token) {
                try { return hotChunkService.executeByToken(server,token,"regenerate"); }
                catch (Exception e) { throw new IllegalStateException(e.getMessage(),e); }
            }

            @Override
            public HotOpResult executeChunkReset(String confirmToken) {
                try {
                    return hotChunkService.executeByToken(server, confirmToken, "reset");
                } catch (Exception e) {
                    throw new RuntimeException(e.getMessage(), e);
                }
            }
        };
        webServer = new ForkWorldWebServer(
                repository, bridge, exportDir,
                ForkWorldConfig.WEB_BIND_HOST.get(),
                ForkWorldConfig.WEB_PORT.get(),
                tok, webTasks
        );
        webServer.enableCleanup(cleanup);
        webServer.enablePlayerRecovery(playerRecovery);
        webServer.attachAssetCache(assetCache);
        webServer.configureTileConcurrency(ForkWorldConfig.WEB_TILE_CONCURRENCY.get());
        webServer.configureTerrain(ForkWorldConfig.WEB_TERRAIN_DISK_MIB.get(), ForkWorldConfig.WEB_TERRAIN_WARMUP.get(),
                ForkWorldConfig.WEB_BIOME_TINT.get(), ForkWorldConfig.WEB_WATER_DEPTH.get(), () -> busy.get() || terrainOverBudget);
        webServer.configureCache(ForkWorldConfig.WEB_CACHE_MIB.get());
        webServer.start();
        return webServer.accessUrl();
    }

    public com.forkworld.core.render.ModAssetCache assetCache() {
        return assetCache;
    }

    public void triggerAssetScan(MinecraftServer srv, boolean forceFull, Consumer<Component> feedback) {
        var cache = this.assetCache;
        if (cache == null || !cache.isEnabled()) {
            feedback.accept(Component.literal("[ForkWorld] Mod asset scanning unavailable (no mods directory)."));
            return;
        }
        int delay = ForkWorldConfig.ASSETS_SCAN_DELAY_MS.get();
        try {
            webTasks.submitAction("assets", () -> {
                var res = cache.scan(delay, forceFull);
                var web = this.webServer;
                if (web != null) web.reloadAssets();
                String summary = String.format(
                        "[ForkWorld] 模组资源扫描完成 (%d ms): 扫描 %d/%d 个 JAR，名称 %d，图标 %d，地形色 %d",
                        res.durationMillis(), res.rescannedJars(), res.jarCount(),
                        res.nameCount(), res.iconCount(), res.colorCount());
                if (srv != null) srv.execute(() -> feedback.accept(Component.literal(summary)));
                return res;
            });
            feedback.accept(Component.literal("[ForkWorld] 已提交模组资源" + (forceFull ? "全量" : "增量") + "扫描任务…"));
        } catch (IllegalStateException busyErr) {
            feedback.accept(Component.literal("[ForkWorld] 当前已有后台任务运行中，请稍后再试。"));
        }
    }

    public synchronized void stopWebServer() {
        if (webServer != null) {
            webServer.close();
            webServer = null;
            playerNames = Map.of();
        }
    }

    public boolean isWebRunning() {
        return webServer != null && webServer.isRunning();
    }

    public String webAccessUrl() {
        return webServer == null ? null : webServer.accessUrl();
    }

    public HotChunkService hotChunkService() {
        return hotChunkService;
    }

    private String resolveWebToken() {
        String cfg = ForkWorldConfig.WEB_TOKEN.get();
        if (cfg != null && !cfg.isBlank()) {
            return cfg.trim();
        }
        Path tokenFile = repoPath.getParent().resolve("web-token.txt");
        try {
            if (Files.isRegularFile(tokenFile)) {
                String saved = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
                if (!saved.isEmpty()) return saved;
            }
            String fresh = ForkWorldWebServer.generateToken();
            Files.createDirectories(tokenFile.getParent());
            Files.writeString(tokenFile, fresh, StandardCharsets.UTF_8);
            return fresh;
        } catch (IOException e) {
            return ForkWorldWebServer.generateToken();
        }
    }

    private void runBlockingBackup(MinecraftServer srv, String reason, String message) throws Exception {
        startBackup(srv, reason, message, false, msg -> LOGGER.info("{}", msg.getString()), ignored -> {})
                .get(120, TimeUnit.SECONDS);
    }

    public synchronized void stop() {
        stopping = true;
        stopWebServer();
        if (server != null && hotChunkService != null) {
            hotChunkService.flushPendingOpsOnShutdown(server);
        }
        if (worker != null) {
            worker.shutdown();
            try {
                if (!worker.awaitTermination(30, TimeUnit.SECONDS)) {
                    LOGGER.warn("ForkWorld worker did not finish within 30s; forcing shutdown");
                    worker.shutdownNow();
                }
            } catch (InterruptedException e) {
                worker.shutdownNow();
                Thread.currentThread().interrupt();
            }
            worker = null;
        }
        if (cleanup != null) {
            try {
                cleanup.freeze(area -> {
                    if (busy.get() || flushing.get()) throw new IOException("备份任务或活动记录仍在写入");
                    for (var player : server.getPlayerList().getPlayers()) {
                        var pos = player.chunkPosition();
                        if (area.dim().equals(player.level().dimension().identifier().toString())
                                && pos.x() >= area.x1() && pos.x() <= area.x2()
                                && pos.z() >= area.z1() && pos.z() <= area.z2())
                            throw new IOException("停服时仍有玩家在清理选区");
                    }
                });
            }
            catch (Exception e) { LOGGER.warn("Cleanup cancelled",e); cleanup = null; }
        }
        if (repository != null) {
            try {
                repository.close();
            } catch (IOException e) {
                LOGGER.warn("Error closing ForkWorld repository", e);
            }
            repository = null;
        }
        if (assetCache != null) {
            assetCache.close();
            assetCache = null;
        }
        server = null;
    }

    public synchronized void afterStop() {
        if (cleanup == null) return;
        try { cleanup.afterStop(s -> LOGGER.info("Region cleanup: {}",s)); }
        catch (Exception e) { LOGGER.error("Region cleanup failed",e); }
        finally { cleanup = null; }
    }

    private volatile Map<String,String> playerNames = Map.of();
    private long atlasTicks;
    private volatile boolean terrainOverBudget;
    private final AtomicBoolean flushing = new AtomicBoolean();

    public void markBuild(ServerLevel level, net.minecraft.core.BlockPos pos, boolean placed) {
        if (repository != null) repository.policies().mark(level.dimension().identifier().toString(),
                pos.getX() >> 4, pos.getZ() >> 4, placed);
    }

    public void onServerTick(MinecraftServer srv) {
        if (webServer != null && atlasTicks % 20 == 0) {
            int threshold = ForkWorldConfig.WEB_TERRAIN_PAUSE_MSPT.get();
            terrainOverBudget = threshold > 0 && srv.getAverageTickTimeNanos() >= threshold * 1_000_000L;
        }
        if (webServer != null && atlasTicks % 100 == 0) {
            var names = new HashMap<String,String>();
            for (var player : srv.getPlayerList().getPlayers())
                names.put(player.getUUID().toString(), player.getName().getString());
            playerNames = Map.copyOf(names);
        }
        if (repository!=null && ++atlasTicks%200==0 && repository.policies().dirty() && flushing.compareAndSet(false,true)) {
            var policies=repository.policies();
            worker.submit(() -> {
                try { policies.flush(); }
                catch (IOException e) { LOGGER.warn("Atlas activity flush failed, retrying",e); }
                finally { flushing.set(false); }
            });
        }
        empty = srv.getPlayerCount() == 0;
        if (assetScanDue && empty && !busy.get()) {
            assetScanDue = false;
            triggerAssetScan(srv, false, msg -> LOGGER.info("{}", msg.getString()));
        }
        if (exits.pending() && handleExit(srv)) return;
        if (!ForkWorldConfig.AUTO_BACKUP_ENABLED.get() || repository == null || busy.get()) {
            return;
        }
        long intervalTicks = ForkWorldConfig.AUTO_BACKUP_INTERVAL_MINUTES.get() * 60L * 20L;
        tickCounter++;
        if (tickCounter < intervalTicks) {
            return;
        }
        tickCounter = 0;

        boolean hasBaseline = DirtyRegionTracker.getInstance().hasBaseline();
        if (ForkWorldConfig.ONLY_WHEN_PLAYERS_ONLINE.get() && hasBaseline && srv.getPlayerCount() == 0) {
            return;
        }

        triggerBackup(srv, "scheduled", "auto", false,
                msg -> LOGGER.info("{}", msg.getString()));
    }

    public void onPlayerLoggedIn() {
        empty = false;
    }

    public void onPlayerLoggedOut(java.util.UUID id) {
        if (isReady() && !stopping) exits.left(id);
    }

    private boolean handleExit(MinecraftServer srv) {
        if (stopping || srv != server || !isReady()) return false;
        empty = srv.getPlayerCount() == 0;
        if (!exits.ready(empty, busy.get())) return false;
        if (ForkWorldConfig.BACKUP_ON_LAST_PLAYER_LEAVE.get()) {
            try {
                startBackup(srv, "last-player-leave", "auto-on-empty", false,
                        msg -> LOGGER.info("{}", msg.getString()), ignored -> {});
            } catch (RuntimeException failure) {
                if (busy.get()) return false;
                exits.consumed();
                LOGGER.error("Could not schedule exit backup", failure);
                return false;
            }
            tickCounter = 0;
        } else if (maintenanceDue) {
            if (!busy.compareAndSet(false, true)) return false;
            worker.submit(() -> {
                try { maintain(activeBranch.get()); }
                finally { releaseWorker(srv); }
            });
        }
        exits.consumed();
        return true;
    }

    private void releaseWorker(MinecraftServer srv) {
        busy.set(false);
        // A long backup can outlive the final unpaused tick. Enqueue a server task as well.
        if (!stopping && exits.pending()) srv.execute(() -> {
            if (exits.pending()) handleExit(srv);
        });
    }

    private void maintain(String branch) {
        maintenanceDue = true;
        var policy = BackupSettings.current();
        var allowed = (java.util.function.BooleanSupplier) () ->
                !stopping && !Thread.currentThread().isInterrupted()
                        && (!policy.idleMaintenance() || empty)
                        && !(exits.pending() && policy.lastLeave());
        if (!allowed.getAsBoolean()) {
            maintenanceState = "等待空服";
            return;
        }
        long start = System.nanoTime();
        maintenanceState = "正在裁剪";
        try {
            int count = repository.pruneBatch(branch, policy.retention(),
                    ForkWorldConfig.MAX_SNAPSHOTS_PER_BRANCH.get(), policy.batchLimit(), allowed);
            gcDue |= count > 0;
            long pruneMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            boolean reachedLimit = count == policy.batchLimit();
            if (gcDue && allowed.getAsBoolean()) {
                maintenanceState = "正在回收";
                var gc = repository.gcAfterPrune(ForkWorldConfig.COMPACT_AFTER_AUTO_PRUNE.get());
                gcDue = false;
                LOGGER.info("Automatic GC reclaimed {} logical bytes", gc.reclaimedStoredBytes());
            }
            maintenanceDue = reachedLimit || gcDue || !allowed.getAsBoolean();
            maintenanceState = "裁剪 " + count + " 份 · " + pruneMs + " ms" +
                    (maintenanceDue ? " · 等待下一次维护" : " · 完成");
            LOGGER.info("Automatic maintenance: {}, total={} ms", maintenanceState,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        } catch (Exception e) {
            gcDue = true;
            maintenanceState = "维护失败，快照已独立提交";
            LOGGER.warn("Automatic maintenance failed", e);
        }
    }

    public boolean isBusy() {
        return busy.get();
    }

    public boolean isReady() {
        return repository != null && worker != null;
    }

    public String activeBranch() {
        return activeBranch.get();
    }

    public Path repoPath() {
        return repoPath;
    }

    public Path exportDir() {
        return exportDir;
    }

    public String lastSummary() {
        return lastSummary.get();
    }

    public long lastBackupMillis() {
        return lastBackupMillis.get();
    }

    public void triggerBackup(MinecraftServer srv, String reason, String message, boolean forceFullScan,
                              Consumer<Component> feedback) {
        try {
            startBackup(srv, reason, message, forceFullScan, feedback, ignored -> {});
        } catch (IllegalStateException e) {
            feedback.accept(Component.literal("[ForkWorld] " + e.getMessage()));
        }
    }

    private CompletableFuture<Long> startBackup(MinecraftServer srv, String reason, String message,
            boolean forceFullScan, Consumer<Component> feedback, Consumer<String> phase) {
        if (!isReady()) throw new IllegalStateException("Repository is not initialized.");
        if (!busy.compareAndSet(false, true))
            throw new IllegalStateException("Another backup or maintenance task is already running.");
        CompletableFuture<Long> completion = new CompletableFuture<>();
        try {
            phase.accept("saving");
            String branch = activeBranch.get();
            boolean useMixin = ForkWorldConfig.USE_MIXIN_DIRTY_TRACKING.get();
            boolean hasBaseline = DirtyRegionTracker.getInstance().hasBaseline();
            boolean fullScan = forceFullScan || !hasBaseline || !useMixin;
            EnvironmentManifest env = ModEnvironmentCollector.collect();
            BackupOptions options = new BackupOptions(
                    branch,
                    reason,
                    message == null ? "" : message,
                    forceFullScan,
                    ForkWorldConfig.ZSTD_LEVEL.get(),
                    ForkWorldConfig.CHECKPOINT_INTERVAL.get()
            );

            feedback.accept(Component.literal("[ForkWorld] Flushing world and starting "
                    + (fullScan ? "full-scan" : "incremental") + " snapshot on branch '" + branch + "'..."));

            // Execute fast non-blocking consistency barrier on the server main thread:
            // flush=false queues dirty chunks to C2ME/IOWorker without stalling the tick thread on fsync,
            // while playerdata, level.dat, and SavedData are still saved synchronously.
            CompletableFuture<BarrierSnapshot> barrierFuture = new CompletableFuture<>();
            srv.execute(() -> {
                long barrierStart = System.nanoTime();
                boolean prevAutoSave = srv.isAutoSave();
                Map<ServerLevel, Boolean> prevNoSave = new HashMap<>();
                List<ServerLevel> levels = new java.util.ArrayList<>();
                try {
                    srv.setAutoSave(false);
                    for (ServerLevel lvl : srv.getAllLevels()) {
                        prevNoSave.put(lvl, lvl.noSave);
                        lvl.noSave = false;
                        levels.add(lvl);
                    }
                    srv.saveEverything(true, false, true);
                    long saved = System.nanoTime();
                    var departures = exits.takeDepartures();
                    boolean lean = ("scheduled".equals(reason) || "last-player-leave".equals(reason))
                            && ForkWorldConfig.LEAN_CAPTURE.get();
                    Map<String, byte[]> captured;
                    if (lean) {
                        var players = new java.util.HashSet<>(departures);
                        for (var player : srv.getPlayerList().getPlayers()) players.add(player.getUUID());
                        captured = preCapturePlayers(worldDir, players);
                    } else captured = preCaptureCriticalFiles(worldDir);
                    long end = System.nanoTime();
                    barrierFuture.complete(new BarrierSnapshot(levels, captured,
                            TimeUnit.NANOSECONDS.toMillis(end - barrierStart),
                            TimeUnit.NANOSECONDS.toMillis(saved - barrierStart),
                            TimeUnit.NANOSECONDS.toMillis(end - saved)));
                } catch (Throwable t) {
                    barrierFuture.completeExceptionally(t);
                } finally {
                    for (Map.Entry<ServerLevel, Boolean> e : prevNoSave.entrySet()) {
                        e.getKey().noSave = e.getValue();
                    }
                    srv.setAutoSave(prevAutoSave);
                }
            });

            barrierFuture.whenComplete((barrier, err) -> {
                if (err != null) {
                    busy.set(false);
                    completion.completeExceptionally(err);
                    LOGGER.error("[ForkWorld] Save barrier failed", err);
                    notifyOnMain(srv, feedback, Component.literal("[ForkWorld] Save barrier failed: " + err.getMessage()));
                    return;
                }
                worker.submit(() -> {
                    DirtyRegionTracker.DrainedEpoch drained = null;
                    phase.accept("flushing");
                    try {
                        long flushStart = System.nanoTime();
                        // Wait for all C2ME/IOWorker queued writes to hit disk OFF the main thread
                        for (ServerLevel lvl : barrier.levels) {
                            lvl.getChunkSource().chunkMap.synchronize(false).join();
                        }
                        drained = DirtyRegionTracker.getInstance().swapAndDrain(worldDir);

                        DirtyHint hint = new DirtyHint(
                                fullScan,
                                drained.relativeSlots(),
                                barrier.preCaptured
                        );
                        long flushMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - flushStart);
                        phase.accept("snapshot");
                        BackupResult res = repository.backup(worldDir, options, hint, env);
                        DirtyRegionTracker.getInstance().setHasBaseline(true);
                        String summary = res.formatSummary() + " | barrier=" + barrier.barrierMillis + "ms"
                                + " save=" + barrier.saveMs + "ms capture=" + barrier.captureMs
                                + "ms (" + barrier.preCaptured.size() + " files) flush=" + flushMs + "ms";
                        lastSummary.set(summary);
                        lastBackupMillis.set(System.currentTimeMillis());
                        LOGGER.info("{}", summary);
                        notifyOnMain(srv, feedback, Component.literal("[ForkWorld] " + summary));

                        var panel = webServer;
                        if (panel != null) panel.clearTileCache();
                        completion.complete(res.snapshotId());
                        // A committed backup must never be reported as failed or requeue its dirty
                        // epoch just because post-commit maintenance failed.
                        try {
                            if (panel != null) panel.warmTerrain(res.snapshotId());
                            if ("scheduled".equals(reason) && ForkWorldConfig.ATLAS_AUTO_EXPORT.get()) {
                                try { repository.policies().runDue(System.currentTimeMillis(), res.snapshotId(), exportDir); }
                                catch (Exception e) { LOGGER.warn("Atlas export failed",e); }
                            }
                            if ("scheduled".equals(reason) || "last-player-leave".equals(reason))
                                maintain(branch);
                        } catch (Exception e) {
                            LOGGER.warn("Post-commit maintenance skipped", e);
                        }
                    } catch (Throwable t) {
                        completion.completeExceptionally(t);
                        DirtyRegionTracker.getInstance().requeueOnFailure(drained);
                        LOGGER.error("[ForkWorld] Backup failed", t);
                        notifyOnMain(srv, feedback, Component.literal("[ForkWorld] Backup failed: " + t.getMessage()));
                    } finally {
                        releaseWorker(srv);
                    }
                });
            }).exceptionally(error -> {
                // whenComplete also propagates barrier failures already handled above.
                if (!completion.isDone()) {
                    busy.set(false);
                    completion.completeExceptionally(error);
                }
                return null;
            });
            return completion;
        } catch (RuntimeException e) {
            busy.set(false);
            throw e;
        }
    }

    public void confirmHot(MinecraftServer srv, String token, Consumer<Component> feedback) {
        try {
            webTasks.submitHotCommand(() -> {
                try {
                    var result = hotChunkService.executeByToken(srv, token);
                    notifyOnMain(srv, feedback, Component.literal("[ForkWorld] " + result.message()
                            + (result.evacuatedPlayers().isEmpty() ? "" : " (evacuated: " + result.evacuatedPlayers() + ")")));
                    return result;
                } catch (Exception e) {
                    notifyOnMain(srv, feedback, Component.literal("[ForkWorld] " + e.getMessage()));
                    throw e;
                }
            });
        } catch (IllegalStateException e) {
            feedback.accept(Component.literal("[ForkWorld] " + e.getMessage()));
        }
    }

    public void runAsync(MinecraftServer srv, Consumer<Component> feedback, RepoTask task) {
        if (!isReady()) {
            feedback.accept(Component.literal("[ForkWorld] Repository is not initialized."));
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            feedback.accept(Component.literal("[ForkWorld] Another task is currently running."));
            return;
        }
        worker.submit(() -> {
            try {
                Component msg = task.run(repository);
                notifyOnMain(srv, feedback, msg);
            } catch (Throwable t) {
                LOGGER.error("[ForkWorld] Task failed", t);
                notifyOnMain(srv, feedback, Component.literal("[ForkWorld] Error: " + t.getMessage()));
            } finally {
                releaseWorker(srv);
            }
        });
    }

    public Component switchBranch(String branchName) throws IOException {
        if (!isReady()) {
            return Component.literal("[ForkWorld] Repository is not initialized.");
        }
        List<BranchInfo> branches = repository.listBranches();
        boolean exists = branches.stream().anyMatch(b -> b.name().equals(branchName));
        if (!exists) {
            throw new IOException("Branch '" + branchName + "' does not exist. Use /forkworld branch create " + branchName);
        }
        activeBranch.set(branchName);
        boolean hasBase = repository.hasAnyCommittedSnapshot(branchName);
        DirtyRegionTracker.getInstance().setHasBaseline(hasBase);
        return Component.literal("[ForkWorld] Active branch switched to '" + branchName + "' (hasBaseline=" + hasBase + ").");
    }

    public RepositoryStats readStats() throws IOException {
        if (!isReady()) {
            throw new IOException("Repository not initialized");
        }
        return repository.stats();
    }

    public List<SnapshotInfo> listSnapshots(String branch, int limit) throws IOException {
        if (!isReady()) {
            throw new IOException("Repository not initialized");
        }
        return repository.listSnapshots(branch, limit);
    }

    public List<BranchInfo> listBranches() throws IOException {
        if (!isReady()) {
            throw new IOException("Repository not initialized");
        }
        return repository.listBranches();
    }

    public BranchInfo createBranch(String name, String fromRef) throws IOException {
        if (!isReady()) {
            throw new IOException("Repository not initialized");
        }
        return repository.createBranch(name, fromRef, "created in-game");
    }

    public DiffResult diff(String refA, String refB) throws IOException {
        if (!isReady()) {
            throw new IOException("Repository not initialized");
        }
        return repository.diff(refA, refB);
    }

    public RestoreResult exportSnapshot(String ref, String outputName) throws IOException {
        if (!isReady()) {
            throw new IOException("Repository not initialized");
        }
        String safeName = outputName.replaceAll("[^a-zA-Z0-9._-]", "_");
        Path out = exportDir.resolve(safeName).normalize();
        if (!out.startsWith(exportDir)) {
            throw new IOException("Invalid export name: " + outputName);
        }
        return repository.restore(ref, out, ModEnvironmentCollector.collect(), false);
    }

    public VerifyReport verify(String ref) throws IOException {
        if (!isReady()) {
            throw new IOException("Repository not initialized");
        }
        return repository.verify(ref);
    }

    public GcStats gc() throws IOException {
        if (!isReady()) {
            throw new IOException("Repository not initialized");
        }
        return repository.gc(false);
    }

    private record BarrierSnapshot(List<ServerLevel> levels, Map<String, byte[]> preCaptured,
                                   long barrierMillis, long saveMs, long captureMs) {
    }

    @FunctionalInterface
    public interface RepoTask {
        Component run(ForkWorldRepository repo) throws Exception;
    }

    private static void notifyOnMain(MinecraftServer srv, Consumer<Component> feedback, Component msg) {
        if (srv != null) {
            srv.execute(() -> feedback.accept(msg));
        } else {
            feedback.accept(msg);
        }
    }

    // Keep the tick path proportional to actual players, never historical world file count.
    private static Map<String,byte[]> preCapturePlayers(Path root, java.util.Set<java.util.UUID> players) {
        Map<String,byte[]> files = new HashMap<>();
        long[] total = {0};
        readBounded(root, root.resolve("level.dat"), files, total);
        for (var id : players) {
            if (total[0] >= MAX_PRECAPTURE_BYTES) break;
            Path file = root.resolve("players/data/" + id + ".dat");
            if (Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                readBounded(root, file, files, total);
        }
        return files;
    }

    /**
     * Quickly copies small critical metadata files (level.dat, players/**, data/**) into memory
     * during the brief save barrier so they are strictly consistent with the flushed chunk state.
     */
    private static Map<String, byte[]> preCaptureCriticalFiles(Path worldRoot) {
        Map<String, byte[]> captured = new HashMap<>();
        long[] total = {0L};
        for (String name : List.of("level.dat", "level.dat_old")) {
            Path p = worldRoot.resolve(name);
            if (Files.isRegularFile(p)) {
                readBounded(worldRoot, p, captured, total);
            }
        }
        for (String dirName : List.of("players", "data")) {
            Path dir = worldRoot.resolve(dirName);
            if (!Files.isDirectory(dir)) continue;
            try {
                Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        if (!attrs.isRegularFile()) return FileVisitResult.CONTINUE;
                        if (total[0] + attrs.size() > MAX_PRECAPTURE_BYTES) {
                            return FileVisitResult.TERMINATE;
                        }
                        readBounded(worldRoot, file, captured, total);
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                LOGGER.warn("[ForkWorld] Pre-capture skipped under {}: {}", dirName, e.getMessage());
            }
        }
        return captured;
    }

    private static void readBounded(Path root, Path file, Map<String, byte[]> out, long[] total) {
        try {
            long sz = Files.size(file);
            if (total[0] + sz > MAX_PRECAPTURE_BYTES) {
                return;
            }
            byte[] data;
            try (var in = Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                data = in.readNBytes((int) sz + 1);
            }
            if (data.length != sz) return;
            out.put(WorldLayoutScanner.toUnixRelative(root, file), data);
            total[0] += data.length;
        } catch (IOException e) {
            LOGGER.warn("[ForkWorld] Failed pre-capturing {}: {}", file, e.getMessage());
        }
    }
}
