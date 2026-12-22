package com.forkworld.core.scanner;

import java.util.BitSet;
import java.util.Collections;
import java.util.Map;

/**
 * Optional runtime hints supplied by the Minecraft mod adapter (e.g. RegionFileMixin)
 * to avoid scanning untouched region files and to supply atomically captured snapshots
 * of small critical files taken while auto-save was paused.
 */
public record DirtyHint(
        boolean fullScanRequired,
        Map<String, BitSet> dirtyMcaSlots,
        Map<String, byte[]> preCapturedRegularFiles
) {
    public DirtyHint {
        dirtyMcaSlots = dirtyMcaSlots == null ? Collections.emptyMap() : dirtyMcaSlots;
        preCapturedRegularFiles = preCapturedRegularFiles == null ? Collections.emptyMap() : preCapturedRegularFiles;
    }

    public static DirtyHint empty() {
        return new DirtyHint(true, Collections.emptyMap(), Collections.emptyMap());
    }
}
