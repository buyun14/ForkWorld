package com.forkworld.neoforge.config;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * Local server configuration for ForkWorld (never synced to clients, keeping client optional).
 */
public final class ForkWorldConfig {
    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.ConfigValue<String> REPO_PATH;
    public static final ModConfigSpec.ConfigValue<String> DEFAULT_BRANCH;
    public static final ModConfigSpec.ConfigValue<String> EXPORT_DIRECTORY;
    public static final ModConfigSpec.BooleanValue IDLE_MAINTENANCE;
    public static final ModConfigSpec.IntValue PRUNE_BATCH_LIMIT;
    public static final ModConfigSpec.BooleanValue LEAN_CAPTURE;
    public static final ModConfigSpec.BooleanValue AUTO_BACKUP_ENABLED;
    public static final ModConfigSpec.IntValue AUTO_BACKUP_INTERVAL_MINUTES;
    public static final ModConfigSpec.BooleanValue ONLY_WHEN_PLAYERS_ONLINE;
    public static final ModConfigSpec.BooleanValue BACKUP_ON_LAST_PLAYER_LEAVE;
    public static final ModConfigSpec.IntValue ZSTD_LEVEL;
    public static final ModConfigSpec.IntValue MAX_SNAPSHOTS_PER_BRANCH;
    public static final ModConfigSpec.BooleanValue COMPACT_AFTER_AUTO_PRUNE;
    public static final ModConfigSpec.IntValue CHECKPOINT_INTERVAL;
    public static final ModConfigSpec.BooleanValue USE_MIXIN_DIRTY_TRACKING;

    // Web UI
    public static final ModConfigSpec.BooleanValue WEB_ENABLED;
    public static final ModConfigSpec.ConfigValue<String> WEB_BIND_HOST;
    public static final ModConfigSpec.IntValue WEB_CACHE_MIB, WEB_TILE_CONCURRENCY;
    public static final ModConfigSpec.IntValue WEB_TERRAIN_DISK_MIB, WEB_TERRAIN_PAUSE_MSPT;
    public static final ModConfigSpec.BooleanValue WEB_TERRAIN_WARMUP, WEB_BIOME_TINT, WEB_WATER_DEPTH;
    public static final ModConfigSpec.IntValue WEB_PORT;
    public static final ModConfigSpec.ConfigValue<String> WEB_TOKEN;

    // Hot chunk operations
    public static final ModConfigSpec.ConfigValue<String> CLEANUP_BACKUPS;
    public static final ModConfigSpec.BooleanValue GUARD_LOKI_LOCATE;
    public static final ModConfigSpec.IntValue MAX_REGENERATE;
    public static final ModConfigSpec.BooleanValue HOT_OP_AUTO_BACKUP;
    public static final ModConfigSpec.BooleanValue ATLAS_AUTO_EXPORT;
    public static final ModConfigSpec.IntValue MAX_HOT_CHUNKS_PER_OP;
    public static final ModConfigSpec.IntValue EVACUATE_BUFFER_CHUNKS;

    // GFS Retention Policy
    public static final ModConfigSpec.IntValue RETAIN_KEEP_LATEST;
    public static final ModConfigSpec.IntValue RETAIN_KEEP_HOURLY;
    public static final ModConfigSpec.IntValue RETAIN_KEEP_DAILY;
    public static final ModConfigSpec.IntValue RETAIN_KEEP_WEEKLY;

    // Mod assets (names, icons, terrain palette)
    public static final ModConfigSpec.BooleanValue ASSETS_AUTO_SCAN_ON_MOD_CHANGE;
    public static final ModConfigSpec.BooleanValue ASSETS_SCAN_ONLY_WHEN_IDLE;
    public static final ModConfigSpec.IntValue ASSETS_SCAN_DELAY_MS;

    static {
        ModConfigSpec.Builder b = new ModConfigSpec.Builder();

        b.push("storage");
        REPO_PATH = b
                .comment("Path to the SQLite CAS repository database, relative to the server directory (or absolute).")
                .define("repoPath", "forkworld/repository.db");
        DEFAULT_BRANCH = b
                .comment("Default branch name used when the server starts.")
                .define("defaultBranch", "main");
        EXPORT_DIRECTORY = b
                .comment("Directory where /forkworld export writes restored worlds, relative to server directory.")
                .define("exportDirectory", "forkworld/exports");
        ZSTD_LEVEL = b
                .comment("Zstd compression level for newly stored blobs (1-19). Level 3 is fast with good ratio.")
                .defineInRange("zstdLevel", 3, 1, 19);
        CHECKPOINT_INTERVAL = b
                .comment("Materialize a full delta checkpoint every N snapshots to bound parent-chain replay time.")
                .defineInRange("checkpointInterval", 50, 5, 500);
        b.pop();

        b.push("backup");
        IDLE_MAINTENANCE = b.comment("Start automatic trimming and GC only when no players are online.",
                "If nobody leaves and the server stays populated, history may exceed the retention goals.")
                .define("idleMaintenance", true);
        PRUNE_BATCH_LIMIT = b.comment("Maximum snapshots removed in a single automatic maintenance pass.")
                .defineInRange("pruneBatchLimit", 8, 1, 64);
        LEAN_CAPTURE = b.comment("Automatic backups only pin level.dat and active player files during the save barrier.",
                "Other metadata is captured by the worker and may reflect later ticks. Disable for legacy capture.")
                .define("leanCapture", true);
        AUTO_BACKUP_ENABLED = b
                .comment("Enable automatic scheduled online backups.")
                .define("autoBackupEnabled", true);
        AUTO_BACKUP_INTERVAL_MINUTES = b
                .comment("Interval in minutes between automatic backups.")
                .defineInRange("autoBackupIntervalMinutes", 30, 1, 1440);
        ONLY_WHEN_PLAYERS_ONLINE = b
                .comment("Skip automatic backups when no players are online (unless the branch has no baseline yet).")
                .define("onlyWhenPlayersOnline", true);
        BACKUP_ON_LAST_PLAYER_LEAVE = b
                .comment("Automatically trigger one incremental backup when the last online player disconnects, even if only player data changed.")
                .define("backupOnLastPlayerLeave", true);
        MAX_SNAPSHOTS_PER_BRANCH = b
                .comment("Legacy simple cap; 0 disables it in favor of GFS [retention] policy.")
                .defineInRange("maxSnapshotsPerBranch", 0, 0, 10000);
        COMPACT_AFTER_AUTO_PRUNE = b
                .comment("After automatic pruning and GC, run SQLite incremental vacuum to shrink the database.",
                        "Leave off on HDDs to reuse freed pages and avoid extra page moves. Manual GC is unchanged.")
                .define("compactAfterAutoPrune", false);
        USE_MIXIN_DIRTY_TRACKING = b
                .comment("Use RegionFile Mixin dirty chunk tracking (compatible with Vanilla and C2ME).")
                .define("useMixinDirtyTracking", true);
        b.pop();

        b.push("web");
        WEB_ENABLED = b
                .comment("Start the embedded ForkWorld Web management & chunk-diff map UI automatically on server start.")
                .define("webEnabled", true);
        WEB_BIND_HOST = b
                .comment("Bind address for the Web UI. Defaults to 127.0.0.1 for safety; set 0.0.0.0 behind a firewall/proxy if needed.")
                .define("webBindHost", "127.0.0.1");
        WEB_CACHE_MIB = b.comment("Estimated Web cache budget in MiB, 0 disables retention. Applies on restart.",
                        "7/8 snapshot indexes, 1/16 map JSON and PNG payloads, 1/16 terrain surfaces. Excludes temporary request allocations.")
                .defineInRange("webCacheMiB", 384, 0, 4096);
        WEB_TILE_CONCURRENCY = b.comment("Concurrent terrain renders. Raise only with spare CPU and memory. Applies on restart.")
                .defineInRange("webTileConcurrency", 2, 1, 8);
        WEB_TERRAIN_DISK_MIB = b.comment("Disposable terrain cache beside the repository, in MiB. 0 disables disk caching.")
                .defineInRange("terrainDiskMiB", 512, 0, 16384);
        WEB_TERRAIN_PAUSE_MSPT = b.comment("Pause background terrain generation at this average tick duration in ms. 0 disables this check.")
                .defineInRange("terrainPauseMspt", 45, 0, 1000);
        WEB_TERRAIN_WARMUP = b.comment("Precompute changed terrain after backup while idle. Requires disk cache.")
                .define("terrainWarmup", true);
        WEB_BIOME_TINT = b.comment("Approximate water and vegetation colors using known biomes.")
                .define("terrainBiomeTint", true);
        WEB_WATER_DEPTH = b.comment("Shade water by depth and blend shallow water with the bed.")
                .define("terrainWaterDepth", true);
        WEB_PORT = b
                .comment("TCP port for the embedded Web UI.")
                .defineInRange("webPort", 8765, 1024, 65535);
        WEB_TOKEN = b
                .comment("Optional static access token. Leave blank to auto-generate a secure random token persisted in forkworld/web-token.txt.")
                .define("webToken", "");
        b.pop();

        b.push("hot_ops");
        GUARD_LOKI_LOCATE = b.comment("Block direct /locate structure unbound:io_loki_bell (Unbound 0.19.0 watchdog risk).")
                .define("guardLokiLocate", true);
        CLEANUP_BACKUPS = b.comment("Original Anvil files retained after offline cleanup. Use another disk for net space savings.")
                .define("cleanupBackups", "forkworld/region-backups");
        MAX_REGENERATE = b.comment("Maximum number of unloaded chunks regenerated immediately per request.")
                .defineInRange("maxImmediateGeneration", 4, 1, 32);
        HOT_OP_AUTO_BACKUP = b
                .comment("Automatically create a safety snapshot before hot chunk restore/reset. Set false for maximum speed (evacuation and confirmation remain enforced).")
                .define("hotOpAutoBackup", true);
        MAX_HOT_CHUNKS_PER_OP = b
                .comment("Safety limit on maximum chunks allowed in a single hot restore/reset operation.")
                .defineInRange("maxHotChunksPerOp", 256, 1, 4096);
        EVACUATE_BUFFER_CHUNKS = b
                .comment("Extra chunk radius around target area when evacuating players to spawn before hot chunk ops.")
                .defineInRange("evacuateBufferChunks", 2, 0, 16);
        b.pop();

        b.push("retention");
        RETAIN_KEEP_LATEST = b
                .comment("GFS retention: always keep the N newest snapshots per branch.")
                .defineInRange("keepLatest", 24, 0, 1000);
        RETAIN_KEEP_HOURLY = b
                .comment("GFS retention: keep the newest snapshot for each of the last N distinct hours.")
                .defineInRange("keepHourly", 12, 0, 720);
        RETAIN_KEEP_DAILY = b
                .comment("GFS retention: keep the newest snapshot for each of the last N distinct days.")
                .defineInRange("keepDaily", 7, 0, 365);
        RETAIN_KEEP_WEEKLY = b
                .comment("GFS retention: keep the newest snapshot for each of the last N distinct weeks.")
                .defineInRange("keepWeekly", 4, 0, 104);
        b.pop();

        b.push("assets");
        ASSETS_AUTO_SCAN_ON_MOD_CHANGE = b
                .comment("Automatically run an incremental mod asset scan when mods/*.jar changes are detected on startup.")
                .define("autoScanOnModChange", false);
        ASSETS_SCAN_ONLY_WHEN_IDLE = b
                .comment("When autoScanOnModChange is enabled, wait until no players are online before starting the scan.")
                .define("scanOnlyWhenIdle", true);
        ASSETS_SCAN_DELAY_MS = b
                .comment("Throttle delay in milliseconds between batches during background mod asset scanning.")
                .defineInRange("scanDelayMs", 15, 0, 1000);
        b.pop();

        ATLAS_AUTO_EXPORT = b.comment("Allow due Atlas rules to export trimmed copies after scheduled backups. Never edits live chunks.")
                .define("atlasAutoExport", false);
        SPEC = b.build();
    }

    private ForkWorldConfig() {
    }
}
