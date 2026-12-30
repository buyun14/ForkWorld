package com.forkworld.web;

import com.forkworld.core.model.BackupPolicy;
import java.util.List;
import java.util.Map;

/**
 * Optional bridge supplied by the live Minecraft server mod (forkworld-neoforge).
 * When running offline via forkworld-cli web, bridge is null.
 */
public interface WebServerBridge {
    default Map<String,java.util.Set<String>> locateTypes() { return Map.of(); }
    default Object locate(String dim, String id, int x, int z) { throw new IllegalArgumentException("未启用隔离查询"); }
    record Landmark(String id, String name, int x, int z) {}
    default java.util.List<Landmark> landmarks(String dim) { return java.util.List.of(); }
    default java.util.Set<String> predictionTypes(String dim) { return java.util.Set.of(); }
    default java.util.List<Landmark> predict(String dim, String id, int x, int z) { return java.util.List.of(); }
    default BackupPolicy backupPolicy() { return null; }
    default BackupPolicy updateBackupPolicy(BackupPolicy expected, BackupPolicy next) {
        throw new UnsupportedOperationException();
    }
    default String maintenanceState() { return ""; }
    default int branchCap() { return 0; }
    default boolean assetsAutoScanEnabled() { return false; }
    default int assetsScanDelayMs() { return 15; }
    default boolean assetsScanOnlyWhenIdle() { return true; }

    record HotOpPreview(
            String token,
            String opType,
            String dimension,
            int x1,
            int z1,
            int x2,
            int z2,
            int totalChunks,
            int loadedChunks,
            int unloadedChunks,
            int forceLoadedChunks,
            List<String> affectedPlayers,
            boolean autoBackupEnabled,
            String resolvedRef, long expiresAtMillis, List<int[]> missing,
            String message
    ) {
    }

    record HotOpResult(
            boolean ok,
            int restoredOrResetChunks,
            int hotSwappedLoadedChunks,
            int deferredChunks,
            List<String> evacuatedPlayers,
            String message
    ) {
    }

    default com.forkworld.core.model.EnvironmentManifest currentEnvironment() {
        return com.forkworld.core.model.EnvironmentManifest.unknown();
    }

    default Map<String,String> onlinePlayers() { return Map.of(); }

    boolean isOnlineServer();

    Map<String, Object> getLiveServerStatus();

    java.util.concurrent.CompletableFuture<Long> triggerBackup(String message, boolean fullScan,
            java.util.function.Consumer<String> phase);

    HotOpPreview previewChunkRestore(String ref, String dimension, int x1, int z1, int x2, int z2);

    HotOpResult executeChunkRestore(String confirmToken);

    HotOpPreview previewChunkReset(String dimension, int x1, int z1, int x2, int z2);

    HotOpResult executeChunkReset(String confirmToken);

    default HotOpPreview previewRegenerate(String dimension,int x1,int z1,int x2,int z2) {
        throw new UnsupportedOperationException();
    }
    default HotOpResult executeRegenerate(String token) { throw new UnsupportedOperationException(); }
}
