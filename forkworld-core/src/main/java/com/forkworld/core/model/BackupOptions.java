package com.forkworld.core.model;

public record BackupOptions(
        String branch,
        String triggerReason,
        String message,
        boolean fullScan,
        int zstdLevel,
        int checkpointInterval
) {
    public BackupOptions {
        if (branch == null || branch.isBlank()) {
            branch = "main";
        }
        if (triggerReason == null || triggerReason.isBlank()) {
            triggerReason = "manual";
        }
        if (message == null) {
            message = "";
        }
        if (zstdLevel < 1 || zstdLevel > 19) {
            zstdLevel = 3;
        }
        if (checkpointInterval < 1) {
            checkpointInterval = 50;
        }
    }

    public static BackupOptions defaults(String branch, String message) {
        return new BackupOptions(branch, "manual", message, false, 3, 50);
    }
}
