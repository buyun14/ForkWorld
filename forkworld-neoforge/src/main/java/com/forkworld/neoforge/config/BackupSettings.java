package com.forkworld.neoforge.config;

import com.forkworld.core.model.BackupPolicy;
import static com.forkworld.neoforge.config.ForkWorldConfig.*;

public final class BackupSettings {
    private BackupSettings() {}

    public static synchronized BackupPolicy current() {
        return new BackupPolicy(
                AUTO_BACKUP_ENABLED.get(),
                AUTO_BACKUP_INTERVAL_MINUTES.get(),
                ONLY_WHEN_PLAYERS_ONLINE.get(),
                BACKUP_ON_LAST_PLAYER_LEAVE.get(),
                IDLE_MAINTENANCE.get(),
                PRUNE_BATCH_LIMIT.get(),
                LEAN_CAPTURE.get(),
                RETAIN_KEEP_LATEST.get(),
                RETAIN_KEEP_HOURLY.get(),
                RETAIN_KEEP_DAILY.get(),
                RETAIN_KEEP_WEEKLY.get());
    }

    public static synchronized BackupPolicy change(BackupPolicy expected, BackupPolicy next) {
        if (!current().equals(expected)) throw new IllegalArgumentException("配置已被修改，请重新读取");
        try {
            set(next);
            SPEC.save();
            return current();
        } catch (RuntimeException failure) {
            set(expected);
            throw failure;
        }
    }

    private static void set(BackupPolicy policy) {
        AUTO_BACKUP_ENABLED.set(policy.scheduled());
        AUTO_BACKUP_INTERVAL_MINUTES.set(policy.intervalMinutes());
        ONLY_WHEN_PLAYERS_ONLINE.set(policy.onlyOnline());
        BACKUP_ON_LAST_PLAYER_LEAVE.set(policy.lastLeave());
        IDLE_MAINTENANCE.set(policy.idleMaintenance());
        PRUNE_BATCH_LIMIT.set(policy.batchLimit());
        LEAN_CAPTURE.set(policy.leanCapture());
        RETAIN_KEEP_LATEST.set(policy.latest());
        RETAIN_KEEP_HOURLY.set(policy.hourly());
        RETAIN_KEEP_DAILY.set(policy.daily());
        RETAIN_KEEP_WEEKLY.set(policy.weekly());
    }
}
