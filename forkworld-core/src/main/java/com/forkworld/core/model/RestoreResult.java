package com.forkworld.core.model;

import java.nio.file.Path;

public record RestoreResult(
        long snapshotId,
        String uuid,
        Path targetDir,
        long restoredChunks,
        long restoredMcaFiles,
        long restoredRegularFiles,
        long totalRawBytes,
        long durationMillis,
        EnvironmentManifest.EnvironmentDiff envDiff
) {
}
