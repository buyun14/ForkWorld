package com.forkworld.core.model;

public record ChunkSummary(
        int chunkX,
        int chunkZ,
        int rawSize,
        int timestamp,
        String hashPrefix
) {
}
