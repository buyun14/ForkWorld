package com.forkworld.core.model;

public record PendingOp(
        long id,
        String opType,
        String dimension,
        int chunkX,
        int chunkZ,
        String snapshotRef,
        long createdAtMillis,
        String status
) {
}
