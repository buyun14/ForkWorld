package com.forkworld.core.model;

/** Immutable, validated subset of server settings exposed to authenticated operators. */
public record BackupPolicy(
        boolean scheduled,
        int intervalMinutes,
        boolean onlyOnline,
        boolean lastLeave,
        boolean idleMaintenance,
        int batchLimit,
        boolean leanCapture,
        int latest,
        int hourly,
        int daily,
        int weekly) {
    public BackupPolicy {
        range(intervalMinutes, 1, 1440, "间隔（分钟）");
        range(batchLimit, 1, 64, "每次最多裁剪（份）");
        range(latest, 0, 1000, "最近快照");
        range(hourly, 0, 720, "小时");
        range(daily, 0, 365, "天");
        range(weekly, 0, 104, "周");
    }

    private static void range(int n, int min, int max, String name) {
        if (n < min || n > max) throw new IllegalArgumentException(name + "应在 " + min + " 到 " + max + " 之间");
    }

    public RetentionPolicy retention() {
        return new RetentionPolicy(latest, hourly, daily, weekly);
    }
}
