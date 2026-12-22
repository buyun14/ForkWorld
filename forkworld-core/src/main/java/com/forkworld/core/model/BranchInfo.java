package com.forkworld.core.model;

public record BranchInfo(
        String name,
        Long headSnapshotId,
        long createdAtMillis,
        String description
) {
}
