package com.forkworld.core.model;

import java.util.Map;

public record RepositoryStats(
        long snapshotCount,
        long branchCount,
        long uniqueBlobs,
        long totalRawBytes,
        long totalStoredBytes,
        long dbFileBytes,
        long walFileBytes,
        Map<String, Long> latestChunkCountsByDimension
) {
    public double compressionRatio() {
        if (totalRawBytes == 0) return 1.0;
        return (double) totalStoredBytes / totalRawBytes;
    }
}
