package com.forkworld.core.model;

import java.util.List;

public record SnapshotInfo(
        long id,
        String uuid,
        Long parentId,
        String branch,
        long createdAtMillis,
        String triggerReason,
        String message,
        boolean isCheckpoint,
        String statsJson,
        EnvironmentManifest envManifest,
        String contentHash,
        long logicalBytes,
        long chunkCount,
        int playerCount,
        String hotspotSummary,
        List<String> tags
) {
    public SnapshotInfo {
        contentHash = contentHash == null ? "" : contentHash;
        hotspotSummary = hotspotSummary == null ? "" : hotspotSummary;
        tags = tags == null ? List.of() : List.copyOf(tags);
    }

    public String shortFingerprint() {
        if (contentHash.isEmpty()) {
            return uuid.length() >= 8 ? uuid.substring(0, 8) : uuid;
        }
        return contentHash.length() >= 12 ? contentHash.substring(0, 12) : contentHash;
    }
}
