package com.forkworld.core.model;

public record TagInfo(
        String name,
        long snapshotId,
        long createdAtMillis,
        String note
) {
}
