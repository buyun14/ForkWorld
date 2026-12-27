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
    private long tickCounter = 0;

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

            playerRecovery = null;
            try {
                playerRecovery = new PlayerRecovery(repoPath, worldDir, ModEnvironmentCollector.collect());
                playerRecovery.onStarting();
            } catch (IOException | RuntimeException e) {
                LOGGER.warn("Player recovery skipped: {}", e.getMessage());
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
        WebServerBridge bridge = new WebServerBridge() {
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
        webServer.enablePlayerRecovery(playerRecovery);
        webServer.configureCache(ForkWorldConfig.WEB_CACHE_MIB.get());
        webServer.start();
        return webServer.accessUrl();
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
        if (repository != null) {
            try {
                repository.close();
            } catch (IOException e) {
                LOGGER.warn("Error closing ForkWorld repository", e);
            }
            repository = null;
        }
        server = null;
    }

    private volatile Map<String,String> playerNames = Map.of();
    private long atlasTicks;
    private final AtomicBoolean flushing = new AtomicBoolean();

    public void markBuild(ServerLevel level, net.minecraft.core.BlockPos pos, boolean placed) {
        if (repository != null) repository.policies().mark(level.dimension().identifier().toString(),
                pos.getX() >> 4, pos.getZ() >> 4, placed);
    }

    public void onServerTick(MinecraftServer srv) {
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

    /**
     * Triggers one final incremental backup after the last player disconnects so trailing
     * progress isn't left unsnapshotted during idle hours.
     */
    public void onPlayerLoggedOut(MinecraftServer srv) {
        if (!ForkWorldConfig.BACKUP_ON_LAST_PLAYER_LEAVE.get() || !isReady() || busy.get()) {
            return;
        }
        // Defer to next tick so PlayerList count reflects the completed disconnect
        srv.execute(() -> {
            if (!isReady() || busy.get()) {
                return;
            }
            if (srv.getPlayerCount() == 0 && DirtyRegionTracker.getInstance().hasBaseline()
                    && DirtyRegionTracker.getInstance().pendingDirtyChunks() > 0) {
                triggerBackup(srv, "last-player-leave", "auto-on-empty", false,
                        msg -> LOGGER.info("{}", msg.getString()));
            }
        });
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
                long barrierStart = System.currentTimeMillis();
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

                    Map<String, byte[]> preCaptured = preCaptureCriticalFiles(worldDir);
                    long barrierMs = System.currentTimeMillis() - barrierStart;
                    barrierFuture.complete(new BarrierSnapshot(levels, preCaptured, barrierMs));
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
                        phase.accept("snapshot");
                        BackupResult res = repository.backup(worldDir, options, hint, env);
                        DirtyRegionTracker.getInstance().setHasBaseline(true);
                        String summary = res.formatSummary() + " | barrier=" + barrier.barrierMillis + "ms";
                        lastSummary.set(summary);
                        lastBackupMillis.set(System.currentTimeMillis());
                        LOGGER.info("{}", summary);
                        notifyOnMain(srv, feedback, Component.literal("[ForkWorld] " + summary));

                        if ("scheduled".equals(reason)) {
                            if (ForkWorldConfig.ATLAS_AUTO_EXPORT.get()) {
                                try { repository.policies().runDue(System.currentTimeMillis(), res.snapshotId(), exportDir); }
                                catch (Exception e) { LOGGER.warn("Atlas export failed",e); }
                            }
                            long pruneStart = System.nanoTime();
                            int pruned = 0;
                            int maxKeep = ForkWorldConfig.MAX_SNAPSHOTS_PER_BRANCH.get();
                            if (maxKeep > 0) {
                                pruned += repository.pruneBranch(branch, maxKeep);
                            }
                            RetentionPolicy policy = new RetentionPolicy(
                                    ForkWorldConfig.RETAIN_KEEP_LATEST.get(),
                                    ForkWorldConfig.RETAIN_KEEP_HOURLY.get(),
                                    ForkWorldConfig.RETAIN_KEEP_DAILY.get(),
                                    ForkWorldConfig.RETAIN_KEEP_WEEKLY.get()
                            );
                            pruned += repository.pruneWithPolicy(branch, policy);
                            if (pruned > 0) {
                                long gcStart = System.nanoTime();
                                boolean compact = ForkWorldConfig.COMPACT_AFTER_AUTO_PRUNE.get();
                                GcStats gc = repository.gcAfterPrune(compact);
                                LOGGER.info("[ForkWorld] Snapshot #{}: auto-pruned {} in {} ms, GC freed {} logical bytes in {} ms (compact={})",
                                        res.snapshotId(), pruned, TimeUnit.NANOSECONDS.toMillis(gcStart - pruneStart),
                                        gc.reclaimedStoredBytes(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - gcStart), compact);
                            }
                        }
                        if (webServer != null) {
                            webServer.clearTileCache();
                        }
                        completion.complete(res.snapshotId());
                    } catch (Throwable t) {
                        completion.completeExceptionally(t);
                        DirtyRegionTracker.getInstance().requeueOnFailure(drained);
                        LOGGER.error("[ForkWorld] Backup failed", t);
                        notifyOnMain(srv, feedback, Component.literal("[ForkWorld] Backup failed: " + t.getMessage()));
                    } finally {
                        busy.set(false);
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
                busy.set(false);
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
                                   long barrierMillis) {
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
            byte[] data = Files.readAllBytes(file);
            out.put(WorldLayoutScanner.toUnixRelative(root, file), data);
            total[0] += data.length;
        } catch (IOException e) {
            LOGGER.warn("[ForkWorld] Failed pre-capturing {}: {}", file, e.getMessage());
        }
    }
}
