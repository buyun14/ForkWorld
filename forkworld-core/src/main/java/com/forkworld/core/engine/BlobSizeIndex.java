package com.forkworld.core.engine;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** SQLite already returns BLOB keys in primary-key order. Bucket offsets narrow the search,
 * but every lookup compares all 32 bytes, including keys with identical prefixes. */
final class BlobSizeIndex {
    private static final int HASH = 32;
    private static final int PAGE = 8192;
    private final List<byte[]> hashes = new ArrayList<>();
    private final List<int[]> sizes = new ArrayList<>();
    private int prefixShift = 8;
    private int[] starts = new int[(1 << 12) + 1];

    private long count, rawBytes, storedBytes;
    private boolean complete = true;

    long count() { return count; }
    long rawBytes() { return rawBytes; }
    long storedBytes() { return storedBytes; }
    boolean complete() { return complete; }

    BlobSizeIndex(Connection db, long limit) throws SQLException, IOException {
        int indexed = 0, next = 0;
        try (var st = db.createStatement();
             var rows = st.executeQuery("SELECT hash,raw_size,stored_size FROM blobs ORDER BY hash")) {
            while (rows.next()) {
                int raw = rows.getInt(2);
                rawBytes += raw;
                storedBytes += rows.getLong(3);
                count++;
                if (!complete) continue;
                // Avoid a fixed 4 MiB directory for small saves. Rebucket the first
                // eight pages once, without a second database scan.
                if (indexed == 8 * PAGE && bytes() + (4L << 20) <= limit) {
                    prefixShift = 0;
                    starts = new int[(1 << 20) + 1];
                    next = 0;
                    for (int i = 0; i < indexed; i++) {
                        int prefix = bucket(hashes.get(i / PAGE), (i % PAGE) * HASH);
                        while (next <= prefix) starts[next++] = i;
                    }
                }
                if (indexed % PAGE == 0 && bytes() + PAGE * 36L + 128 > limit) {
                    complete = false;
                    hashes.clear();
                    sizes.clear();
                    continue;
                }
                byte[] hash = rows.getBytes(1);
                if (hash.length != HASH) throw new IOException("Invalid blob key length");
                int bucket = bucket(hash, 0);
                while (next <= bucket) starts[next++] = indexed;
                int n = indexed % PAGE;
                if (n == 0) {
                    hashes.add(new byte[PAGE * HASH]);
                    sizes.add(new int[PAGE]);
                }
                System.arraycopy(hash, 0, hashes.getLast(), n * HASH, HASH);
                sizes.getLast()[n] = raw;
                indexed++;
            }
        }
        Arrays.fill(starts, next, starts.length, indexed);
    }

    private int bucket(byte[] hash, int i) {
        return (((hash[i] & 255) << 12) | ((hash[i + 1] & 255) << 4) | ((hash[i + 2] & 255) >>> 4)) >>> prefixShift;
    }

    int getOrDefault(byte[] hash, int offset, int missing) {
        if (!complete) throw new IllegalStateException("Totals only");
        int bucket = bucket(hash, offset);
        int low = starts[bucket], high = starts[bucket + 1];
        while (low < high) {
            int index = (low + high) >>> 1, pos = (index % PAGE) * HASH;
            int cmp = Arrays.compareUnsigned(hash, offset, offset + HASH,
                    hashes.get(index / PAGE), pos, pos + HASH);
            if (cmp == 0) return sizes.get(index / PAGE)[index % PAGE];
            if (cmp < 0) high = index;
            else low = index + 1;
        }
        return missing;
    }

    long bytes() { return 128L + 4L * starts.length + hashes.size() * (PAGE * 36L + 128); }
}
