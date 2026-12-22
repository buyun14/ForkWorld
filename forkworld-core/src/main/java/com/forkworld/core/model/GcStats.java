package com.forkworld.core.model;

public record GcStats(
        long totalBlobsBefore,
        long deletedBlobs,
        long reclaimedStoredBytes,
        long reclaimedRawBytes,
        long dbBytesBefore,
        long dbBytesAfter,
        long durationMillis
) {
}
