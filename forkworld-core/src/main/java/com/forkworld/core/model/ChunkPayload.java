package com.forkworld.core.model;

public record ChunkPayload(
        byte[] rawNbt,
        int origCodec,
        int timestamp,
        String regionPath,
        int slotIndex
) {
}
