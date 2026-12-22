package com.forkworld.core.model;

public record ChunkDiffEntry(
        int chunkX,
        int chunkZ,
        DiffStatus status,
        int rawSizeA,
        int rawSizeB,
        int timestampA,
        int timestampB
) {
    public enum DiffStatus {
        UNCHANGED,
        ADDED,
        MODIFIED,
        DELETED
    }
}
