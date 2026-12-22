package com.forkworld.neoforge.backup;

import com.forkworld.core.anvil.AnvilRegionReader;
import com.forkworld.core.scanner.WorldLayoutScanner;

import java.nio.file.Path;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lock-free double-buffered epoch tracker recording dirty (regionPath, chunkSlot) coordinates
 * written through RegionFile (Vanilla and C2ME).
 */
public final class DirtyRegionTracker {
    private static final DirtyRegionTracker INSTANCE = new DirtyRegionTracker();

    private final AtomicReference<ConcurrentHashMap<Path, AtomicLongArray>> activeEpoch =
            new AtomicReference<>(new ConcurrentHashMap<>());
    private final AtomicBoolean enabled = new AtomicBoolean(true);
    private final AtomicBoolean hasBaseline = new AtomicBoolean(false);
    private final AtomicLong totalMarkedEvents = new AtomicLong(0);

    private DirtyRegionTracker() {
    }

    public static DirtyRegionTracker getInstance() {
        return INSTANCE;
    }

    public void setEnabled(boolean value) {
        enabled.set(value);
    }

    public boolean isEnabled() {
        return enabled.get();
    }

    public void setHasBaseline(boolean value) {
        hasBaseline.set(value);
    }

    public boolean hasBaseline() {
        return hasBaseline.get();
    }

    public long totalMarkedEvents() {
        return totalMarkedEvents.get();
    }

    public int pendingDirtyRegions() {
        return activeEpoch.get().size();
    }

    public int pendingDirtyChunks() {
        int count = 0;
        for (AtomicLongArray bits : activeEpoch.get().values()) {
            for (int i = 0; i < 16; i++) {
                count += Long.bitCount(bits.get(i));
            }
        }
        return count;
    }

    /**
     * Marks a chunk slot dirty in the current epoch. Safe to invoke from any I/O thread
     * (including C2ME storage threads) with zero allocation after the first write to a region.
     */
    public void markDirty(Path regionFilePath, int chunkX, int chunkZ) {
        if (!enabled.get() || regionFilePath == null) {
            return;
        }
        int slot = AnvilRegionReader.slotIndex(chunkX, chunkZ);
        int wordIdx = slot >>> 6;
        long mask = 1L << (slot & 63);
        Path norm = regionFilePath.toAbsolutePath().normalize();

        ConcurrentHashMap<Path, AtomicLongArray> map = activeEpoch.get();
        AtomicLongArray bits = map.computeIfAbsent(norm, k -> new AtomicLongArray(16));
        long prev;
        do {
            prev = bits.get(wordIdx);
            if ((prev & mask) != 0L) {
                return;
            }
        } while (!bits.compareAndSet(wordIdx, prev, prev | mask));
        totalMarkedEvents.incrementAndGet();
    }

    public record DrainedEpoch(Map<Path, AtomicLongArray> raw, Map<String, BitSet> relativeSlots) {
    }

    /**
     * Atomically swaps out the current epoch map for a fresh empty one and converts
     * recorded region paths into world-relative slot BitSets.
     */
    public DrainedEpoch swapAndDrain(Path worldRoot) {
        Path normRoot = worldRoot.toAbsolutePath().normalize();
        ConcurrentHashMap<Path, AtomicLongArray> drained = activeEpoch.getAndSet(new ConcurrentHashMap<>());
        Map<String, BitSet> relative = new HashMap<>(drained.size() * 2);

        for (Map.Entry<Path, AtomicLongArray> e : drained.entrySet()) {
            Path p = e.getKey();
            if (!p.startsWith(normRoot)) {
                continue;
            }
            String rel = WorldLayoutScanner.toUnixRelative(normRoot, p);
            BitSet set = new BitSet(AnvilRegionReader.SLOT_COUNT);
            AtomicLongArray arr = e.getValue();
            for (int w = 0; w < 16; w++) {
                long word = arr.get(w);
                while (word != 0L) {
                    int bit = Long.numberOfTrailingZeros(word);
                    set.set((w << 6) + bit);
                    word &= (word - 1L);
                }
            }
            if (!set.isEmpty()) {
                relative.put(rel, set);
            }
        }
        return new DrainedEpoch(drained, relative);
    }

    /**
     * Re-merges drained dirty bits back into the active epoch when a backup fails,
     * ensuring no chunk writes are silently lost.
     */
    public void requeueOnFailure(DrainedEpoch drained) {
        if (drained == null || drained.raw().isEmpty()) {
            return;
        }
        ConcurrentHashMap<Path, AtomicLongArray> map = activeEpoch.get();
        for (Map.Entry<Path, AtomicLongArray> e : drained.raw().entrySet()) {
            AtomicLongArray dst = map.computeIfAbsent(e.getKey(), k -> new AtomicLongArray(16));
            AtomicLongArray src = e.getValue();
            for (int w = 0; w < 16; w++) {
                long add = src.get(w);
                if (add == 0L) continue;
                long prev;
                do {
                    prev = dst.get(w);
                } while (!dst.compareAndSet(w, prev, prev | add));
            }
        }
    }

    public void reset() {
        activeEpoch.set(new ConcurrentHashMap<>());
        hasBaseline.set(false);
        totalMarkedEvents.set(0);
    }
}
