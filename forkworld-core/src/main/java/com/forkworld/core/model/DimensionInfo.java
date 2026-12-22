package com.forkworld.core.model;

public record DimensionInfo(
        String dimension,
        long chunkCount,
        long rawBytes,
        int minChunkX,
        int maxChunkX,
        int minChunkZ,
        int maxChunkZ
) {
}
