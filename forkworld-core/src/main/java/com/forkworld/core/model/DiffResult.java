package com.forkworld.core.model;

import java.util.List;
import java.util.Map;

public record DiffResult(
        long snapshotA,
        long snapshotB,
        Map<String, DimensionChunkDiff> chunkDiffsByDimension,
        List<String> addedFiles,
        List<String> modifiedFiles,
        List<String> deletedFiles,
        EnvironmentManifest.EnvironmentDiff envDiff
) {
    public record DimensionChunkDiff(long added, long modified, long deleted) {
        public long total() {
            return added + modified + deleted;
        }
    }
}
