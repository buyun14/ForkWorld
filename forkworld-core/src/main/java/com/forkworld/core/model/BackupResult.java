package com.forkworld.core.model;

public record BackupResult(
        long snapshotId,
        String uuid,
        String branch,
        boolean isCheckpoint,
        long durationMillis,
        long totalMcaFiles,
        long skippedMcaFiles,
        long readChunks,
        long changedChunks,
        long deletedChunks,
        long dedupedChunks,
        long totalRegularFiles,
        long skippedRegularFiles,
        long changedRegularFiles,
        long deletedRegularFiles,
        long rawBytesProcessed,
        long newBlobsStored,
        long newStoredBytes
) {
    public String formatSummary() {
        return String.format(
                "Snapshot #%d [%s] (%s) in %d ms | chunks: read=%d changed=%d deleted=%d deduped=%d (mca skipped=%d/%d) | files: changed=%d deleted=%d skipped=%d/%d | newBlobs=%d (+%s compressed)",
                snapshotId, branch, uuid.substring(0, 8), durationMillis,
                readChunks, changedChunks, deletedChunks, dedupedChunks, skippedMcaFiles, totalMcaFiles,
                changedRegularFiles, deletedRegularFiles, skippedRegularFiles, totalRegularFiles,
                newBlobsStored, humanBytes(newStoredBytes)
        );
    }

    public static String humanBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format("%.1f KiB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format("%.2f MiB", mb);
        return String.format("%.2f GiB", mb / 1024.0);
    }
}
