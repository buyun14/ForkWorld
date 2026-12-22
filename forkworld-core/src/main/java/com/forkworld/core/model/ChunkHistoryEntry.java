package com.forkworld.core.model;

public record ChunkHistoryEntry(
        long snapshotId,
        String branch,
        long createdAtMillis,
        String message,
        boolean deleted,
        String hashPrefix,
        int rawSize,
        int timestamp
) {
}
