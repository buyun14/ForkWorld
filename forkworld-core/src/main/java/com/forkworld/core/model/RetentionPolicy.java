package com.forkworld.core.model;

/**
 * Grandfather-Father-Son (GFS) retention policy inspired by Proxmox Backup Server / PrimeBackup.
 * Always keeps branch heads and tagged snapshots regardless of these counts.
 */
public record RetentionPolicy(
        int keepLatest,
        int keepHourly,
        int keepDaily,
        int keepWeekly
) {
    public RetentionPolicy {
        if (keepLatest < 0) keepLatest = 0;
        if (keepHourly < 0) keepHourly = 0;
        if (keepDaily < 0) keepDaily = 0;
        if (keepWeekly < 0) keepWeekly = 0;
    }

    public static RetentionPolicy defaults() {
        return new RetentionPolicy(24, 12, 7, 4);
    }

    public boolean isUnlimited() {
        return keepLatest == 0 && keepHourly == 0 && keepDaily == 0 && keepWeekly == 0;
    }
}
