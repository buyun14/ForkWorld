package com.forkworld.core.storage;

import com.forkworld.core.model.ByteArrayKey;
import com.forkworld.core.model.GcStats;
import com.forkworld.core.model.VerifyReport;

import java.io.IOException;
import java.util.Collection;
import java.util.Set;

/**
 * Pluggable Content-Addressable Storage (CAS) backend interface.
 * V1 implements this with SQLite WAL inline blobs; future versions may swap in
 * a sharded SQLite or Packfile backend without changing higher layers.
 */
public interface BlobStore {
    record PutResult(ByteArrayKey hash, boolean inserted, int rawSize, int storedSize) {
    }

    /**
     * Stores raw uncompressed bytes under their SHA-256 digest if not already present.
     */
    PutResult putIfAbsent(byte[] rawBytes, int zstdLevel) throws IOException;

    /**
     * Retrieves and decompresses bytes for the given digest, verifying SHA-256 integrity.
     */
    byte[] get(ByteArrayKey hash) throws IOException;

    boolean exists(ByteArrayKey hash) throws IOException;

    VerifyReport verifyAll() throws IOException;

    VerifyReport verifyHashes(Collection<ByteArrayKey> hashes) throws IOException;

    GcStats deleteUnreferenced(Set<ByteArrayKey> reachableHashes, boolean vacuum) throws IOException;
}
