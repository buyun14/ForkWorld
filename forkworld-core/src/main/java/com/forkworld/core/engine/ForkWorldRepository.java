package com.forkworld.core.engine;

import com.forkworld.core.anvil.AnvilRegionReader;
import com.forkworld.core.anvil.AnvilRegionWriter;
import com.forkworld.core.model.BackupOptions;
import com.forkworld.core.model.BackupResult;
import com.forkworld.core.model.BranchInfo;
import com.forkworld.core.model.ByteArrayKey;
import com.forkworld.core.render.SurfaceCache;
import com.forkworld.core.render.ChunkTopDownRenderer.ChunkPixels;
import com.forkworld.core.model.ChunkDiffEntry;
import com.forkworld.core.model.ChunkHistoryEntry;
import com.forkworld.core.model.ChunkPayload;
import com.forkworld.core.model.ChunkSummary;
import com.forkworld.core.model.DiffResult;
import com.forkworld.core.model.DimensionInfo;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.model.GcStats;
import com.forkworld.core.model.PendingOp;
import com.forkworld.core.model.RepositoryStats;
import com.forkworld.core.model.RestoreResult;
import com.forkworld.core.model.RetentionPolicy;
import com.forkworld.core.model.SnapshotInfo;
import com.forkworld.core.model.TagInfo;
import com.forkworld.core.model.VerifyReport;
import com.forkworld.core.scanner.DirtyHint;
import com.forkworld.core.scanner.WorldLayoutScanner;
import com.forkworld.core.storage.RepositoryDatabase;
import com.forkworld.core.storage.SqliteBlobStore;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Core ForkWorld repository engine managing chunk-level CAS backups, branches,
 * snapshots, lossless restores, diffs, verification, and garbage collection.
 * Thread-safe via synchronized repository operations.
 */
public final class ForkWorldRepository implements AutoCloseable {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final RepositoryDatabase db;
    private final SqliteBlobStore blobStore;

    private record ChunkRef(ByteArrayKey hash, int origCodec, int timestamp) {
    }

    private record FileRef(ByteArrayKey hash, long fileSize, long mtimeMillis) {
    }

    private record CachedEntry(long mtimeMillis, long fileSize, byte[] mcaHeader) {
    }

    private static final class SnapshotState {
        final Map<String, Map<Integer, ChunkRef>> chunks = new HashMap<>();
        final Map<String, FileRef> files = new HashMap<>();

        void putChunk(String regionPath, int slot, ChunkRef ref) {
            chunks.computeIfAbsent(regionPath, k -> new HashMap<>()).put(slot, ref);
        }

        void removeChunk(String regionPath, int slot) {
            Map<Integer, ChunkRef> m = chunks.get(regionPath);
            if (m != null) {
                m.remove(slot);
                if (m.isEmpty()) {
                    chunks.remove(regionPath);
                }
            }
        }
    }

    // Only read views enter this LRU. Never retain NBT, or publish in-progress backup state.
    private record View(Object value, long bytes) {}
    private final LinkedHashMap<Object, View> views = new LinkedHashMap<>(8, .75f, true);
    private long viewBudget, viewBytes;
    private long externalVersion = -1;

    public synchronized void setViewCacheMiB(int mib) {
        if (mib < 0) throw new IllegalArgumentException("Negative cache budget");
        viewBudget = (long) mib << 20;
        resetViews();
    }

    private void resetViews() {
        views.values().forEach(this::discardView);
        views.clear();
        viewBytes = 0;
    }

    // Repository operations hold this monitor. Other connections can also commit in WAL mode.
    private Object cachedView(Object key) throws IOException {
        if (viewBudget == 0) return null;
        try (Statement st = db.connection().createStatement()) {
            long version = queryLong(st, "PRAGMA data_version");
            if (version != externalVersion) resetViews();
            externalVersion = version;
        } catch (SQLException e) {
            throw new IOException("Cannot validate read cache", e);
        }
        View hit = views.get(key);
        return hit == null ? null : hit.value();
    }

    // Atlas activity flushes and tag edits do not change blob sizes or snapshot counts.
    private void invalidateAggregates() {
        for (String key : List.of("stats", "sizes")) {
            View removed = views.remove(key);
            if (removed != null) viewBytes -= removed.bytes();
        }
    }

    private void discardView(View view) {
        viewBytes -= view.value() instanceof MapSnapshot map ? map.release() : view.bytes();
    }

    private <T> T retainView(Object key, T value, long bytes) {
        if (bytes > viewBudget) return value;
        View old = views.remove(key);
        if (old != null) discardView(old);
        views.put(key, new View(value, bytes));
        viewBytes += value instanceof MapSnapshot map ? map.retain() : bytes;
        while (viewBytes > viewBudget) discardView(views.pollFirstEntry().getValue());
        return value;
    }

    private SnapshotState viewState(long id) throws IOException {
        SnapshotState existing = (SnapshotState) cachedView(id);
        if (existing != null) return existing;
        SnapshotState state = resolveSnapshotState(id);
        long slots = state.chunks.values().stream().mapToLong(Map::size).sum();
        return retainView(id, state, 512L + slots * 208L + state.chunks.size() * 512L + state.files.size() * 384L);
    }

    private record MapView(long id) {}

    private MapSnapshot mapView(long id) throws IOException {
        var conn = db.connection();
        var chain = new ArrayList<Long>();
        MapSnapshot base = null;
        try (var query = conn.prepareStatement(
                "SELECT parent_id,is_checkpoint FROM snapshots WHERE id=? AND status='COMMITTED'")) {
            for (long cursor = id; cursor != 0;) {
                base = (MapSnapshot) cachedView(new MapView(cursor));
                if (base != null) break;
                chain.add(cursor);
                query.setLong(1, cursor);
                try (var row = query.executeQuery()) {
                    if (!row.next()) throw new IOException("Incomplete map snapshot chain");
                    long parent = row.getBoolean(2) ? 0 : row.getLong(1);
                    if (parent >= cursor) throw new IOException("Invalid map snapshot parent");
                    cursor = parent;
                }
            }
            if (chain.isEmpty()) return base;
            var result = new MapSnapshot(base);
            for (long snapshot : chain.reversed()) {
                // The timeline normally opens the latest pair. Keep its parent if the budget allows.
                if (snapshot == id && chain.size() > 1 && viewBudget > 0) {
                    long bytes = result.bytes();
                    if (bytes <= viewBudget / 2) {
                        base = retainView(new MapView(chain.get(1)), result, bytes);
                        result = new MapSnapshot(base);
                    }
                }
                result.apply(conn, snapshot, base);
            }
            return retainView(new MapView(id), result, result.bytes());
        } catch (SQLException e) {
            throw new IOException("Cannot resolve map snapshot #" + id, e);
        }
    }

    private record IndexedMap(MapSnapshot map, BlobSizeIndex sizes) {}

    // A map request needs every size. The overview needs totals only, so stop retaining
    // keys at half the budget and leave room for the snapshot itself.
    private IndexedMap indexedMap(long id, boolean overview) throws IOException {
        var sizes = (BlobSizeIndex) cachedView("sizes");
        if (sizes != null) return new IndexedMap(mapView(id), sizes);
        if (overview && viewBudget < (16L << 20)) return new IndexedMap(mapView(id), null);

        MapSnapshot map;
        if (viewBudget > 0 && cachedView(new MapView(id)) == null) {
            long version = externalVersion;
            String url = "jdbc:sqlite:" + dbPath().toUri().toASCIIString() + "?mode=ro";
            long limit = overview ? viewBudget / 2 : Long.MAX_VALUE;
            // The worker owns a separate read-only connection and never takes the repository
            // monitor. Close it before returning, even if loading the snapshot fails.
            try (var worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var task = worker.submit(() -> {
                    try (var reader = java.sql.DriverManager.getConnection(url)) {
                        return new BlobSizeIndex(reader, limit);
                    }
                });
                map = mapView(id);
                try {
                    sizes = task.get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted building map index", interrupted);
                } catch (java.util.concurrent.ExecutionException unavailable) {
                    // The secondary connection is optional. Retry on the main connection below.
                }
            }
            cachedView(new MapView(id)); // invalidate both projections on external commits
            if (version != externalVersion) sizes = null;
        } else {
            map = mapView(id);
        }
        if (sizes == null && !overview) {
            try {
                sizes = new BlobSizeIndex(db.connection(), Long.MAX_VALUE);
            } catch (SQLException e) {
                throw new IOException("Cannot read map object sizes", e);
            }
        }
        if (sizes != null && sizes.complete()) retainView("sizes", sizes, sizes.bytes());
        return new IndexedMap(map, sizes);
    }

    private final AtlasPolicies policies;

    public AtlasPolicies policies() { return policies; }

    private ForkWorldRepository(RepositoryDatabase db) throws IOException {
        this.db = db;
        this.blobStore = new SqliteBlobStore(db);
        this.policies = new AtlasPolicies(this,db.connection());
    }

    public static ForkWorldRepository open(Path dbPath) throws IOException {
        var db=RepositoryDatabase.open(dbPath);
        try { return new ForkWorldRepository(db); }
        catch (IOException e) { db.close(); throw e; }
    }

    public Path dbPath() {
        return db.dbPath();
    }

    public synchronized boolean hasAnyCommittedSnapshot(String branch) throws IOException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "SELECT head_snapshot FROM branches WHERE name = ?")) {
            ps.setString(1, branch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getObject(1) != null;
            }
        } catch (SQLException e) {
            throw new IOException("Failed to inspect branch " + branch, e);
        }
    }

    public synchronized BackupResult backup(Path worldDir, BackupOptions options, DirtyHint dirtyHint, EnvironmentManifest env)
            throws IOException {
        long startMs = System.currentTimeMillis();
        Path normalizedWorld = worldDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalizedWorld)) {
            throw new IOException("World directory does not exist: " + normalizedWorld);
        }
        DirtyHint hint = dirtyHint == null ? DirtyHint.empty() : dirtyHint;
        EnvironmentManifest manifest = env == null ? EnvironmentManifest.unknown() : env;
        String branch = options.branch();

        Connection conn = db.connection();
        boolean prevAutoCommit = true;
        try {
            Long parentId = findBranchHead(branch);
            int distanceFromCheckpoint = parentId == null ? 0 : distanceSinceLastCheckpoint(parentId);
            boolean isCheckpoint = (parentId == null) || (distanceFromCheckpoint + 1 >= options.checkpointInterval());
            boolean useScanCache = !options.fullScan() && parentId != null;

            SnapshotState pinned = parentId == null ? null : (SnapshotState) cachedView(parentId);
            SnapshotState parentState = parentId == null ? new SnapshotState()
                    : pinned != null ? pinned : resolveSnapshotState(parentId);
            Map<String, CachedEntry> scanCache = useScanCache ? loadScanCache(branch) : new HashMap<>();

            // A small increment should not load every historical blob. Legacy snapshots without
            // logical size and checkpoints still use the full accounting path.
            long parentBytes = !isCheckpoint && useScanCache
                    ? resolveSnapshotInfo(Long.toString(parentId)).logicalBytes() : 0;
            var sizes = new BackupSizes(parentBytes > 0);

            WorldLayoutScanner.ScanResult scan = WorldLayoutScanner.scan(normalizedWorld, db.dbPath());
            long now = System.currentTimeMillis();
            String snapUuid = UUID.randomUUID().toString();

            // Counters
            long totalMca = scan.mcaFiles().size();
            long skippedMca = 0;
            long readChunks = 0;
            long changedChunks = 0;
            long deletedChunks = 0;
            long dedupedChunks = 0;
            long totalReg = scan.regularFiles().size();
            long skippedReg = 0;
            long changedReg = 0;
            long deletedReg = 0;
            long rawBytesProcessed = 0;
            long newBlobsStored = 0;
            long newStoredBytes = 0;

            List<SqliteBlobStore.EncodedBlob> newBlobs = new ArrayList<>();
            Map<String, CachedEntry> nextScanCache = new HashMap<>();
            // State resulting from this snapshot (used for checkpoint materialization)
            SnapshotState currentState = new SnapshotState();
            List<Object[]> chunkDeltaRows = new ArrayList<>(); // [regionPath, slot, deleted, hashBytes, codec, ts]
            List<Object[]> fileDeltaRows = new ArrayList<>();  // [relPath, deleted, hashBytes, size, mtime]

            // 1. Process regular files
            Set<String> seenRegular = new HashSet<>(scan.regularFiles().size() * 2);
            for (WorldLayoutScanner.ScannedFile sf : scan.regularFiles()) {
                String rel = sf.relPath();
                seenRegular.add(rel);

                byte[] preCaptured = hint.preCapturedRegularFiles().get(rel);
                FileRef parentRef = parentState.files.get(rel);
                CachedEntry cached = scanCache.get(rel);

                FileRef curRef;
                if (preCaptured == null && useScanCache && parentRef != null && cached != null
                        && cached.mtimeMillis() == sf.mtimeMillis() && cached.fileSize() == sf.size()) {
                    curRef = parentRef;
                    skippedReg++;
                    nextScanCache.put(rel, cached);
                } else {
                    byte[] data = preCaptured != null ? preCaptured : Files.readAllBytes(sf.absPath());
                    rawBytesProcessed += data.length;
                    ByteArrayKey hash = SqliteBlobStore.sha256(data);
                    if ((parentRef == null || !parentRef.hash().equals(hash)) && sizes.isNew(hash, data.length)) {
                        SqliteBlobStore.EncodedBlob enc = SqliteBlobStore.encode(data, options.zstdLevel());
                        newBlobs.add(enc);
                        newBlobsStored++;
                        newStoredBytes += enc.storedSize();
                    }
                    curRef = new FileRef(hash, data.length, sf.mtimeMillis());
                    // Barrier bytes can predate the stat above. Do not cache that mixed pair.
                    if (preCaptured == null) nextScanCache.put(rel, new CachedEntry(sf.mtimeMillis(), data.length, null));
                }

                currentState.files.put(rel, curRef);
                boolean differs = parentRef == null || !parentRef.hash().equals(curRef.hash());
                if (differs) {
                    changedReg++;
                }
                if (isCheckpoint || differs) {
                    fileDeltaRows.add(new Object[]{rel, 0, curRef.hash().bytes(), curRef.fileSize(), curRef.mtimeMillis()});
                }
            }
            // Also include any pre-captured file that wasn't on disk yet
            for (Map.Entry<String, byte[]> entry : hint.preCapturedRegularFiles().entrySet()) {
                String rel = entry.getKey();
                if (seenRegular.contains(rel)) continue;
                seenRegular.add(rel);
                byte[] data = entry.getValue();
                rawBytesProcessed += data.length;
                ByteArrayKey hash = SqliteBlobStore.sha256(data);
                if (sizes.isNew(hash, data.length)) {
                    SqliteBlobStore.EncodedBlob enc = SqliteBlobStore.encode(data, options.zstdLevel());
                    newBlobs.add(enc);
                    newBlobsStored++;
                    newStoredBytes += enc.storedSize();
                }
                FileRef parentRef = parentState.files.get(rel);
                FileRef curRef = new FileRef(hash, data.length, now);
                currentState.files.put(rel, curRef);
                boolean differs = parentRef == null || !parentRef.hash().equals(curRef.hash());
                if (differs) {
                    changedReg++;
                }
                if (isCheckpoint || differs) {
                    fileDeltaRows.add(new Object[]{rel, 0, curRef.hash().bytes(), curRef.fileSize(), curRef.mtimeMillis()});
                }
            }
            // Deleted regular files
            for (String prevPath : parentState.files.keySet()) {
                if (!seenRegular.contains(prevPath)) {
                    deletedReg++;
                    if (!isCheckpoint) {
                        fileDeltaRows.add(new Object[]{prevPath, 1, null, 0L, 0L});
                    }
                }
            }

            var starts = new StructureIndex.Batch();
            // 2. Process Anvil .mca region files
            Set<String> seenRegions = new HashSet<>(scan.mcaFiles().size() * 2);
            for (WorldLayoutScanner.ScannedFile sf : scan.mcaFiles()) {
                String rel = sf.relPath();
                seenRegions.add(rel);

                Map<Integer, ChunkRef> parentRegion = parentState.chunks.getOrDefault(rel, Collections.emptyMap());
                CachedEntry cached = scanCache.get(rel);
                BitSet mixinDirtySlots = hint.dirtyMcaSlots().get(rel);

                boolean metadataMatches = cached != null
                        && cached.mtimeMillis() == sf.mtimeMillis()
                        && cached.fileSize() == sf.size()
                        && cached.mcaHeader() != null;

                // Fast skip: untouched region file
                if (useScanCache && metadataMatches && mixinDirtySlots == null) {
                    skippedMca++;
                    nextScanCache.put(rel, cached);
                    if (!parentRegion.isEmpty()) {
                        // Neither state mutates this region again during the backup.
                        currentState.chunks.put(rel, parentRegion);
                        if (isCheckpoint) {
                            for (Map.Entry<Integer, ChunkRef> ce : parentRegion.entrySet()) {
                                ChunkRef r = ce.getValue();
                                chunkDeltaRows.add(new Object[]{rel, ce.getKey(), 0, r.hash().bytes(), r.origCodec(), r.timestamp()});
                            }
                        }
                    }
                    continue;
                }

                // Read header and compute slots needing decode
                byte[] newHeader = AnvilRegionReader.readHeader(sf.absPath());
                BitSet presentSlots = AnvilRegionReader.getPresentSlots(newHeader);
                BitSet slotsToRead;
                if (useScanCache && cached != null && cached.mcaHeader() != null) {
                    slotsToRead = AnvilRegionReader.diffHeaderSlots(cached.mcaHeader(), newHeader);
                    if (mixinDirtySlots != null) {
                        slotsToRead.or(mixinDirtySlots);
                    }
                    // Also read any slot present on disk that parent doesn't know about (safety net)
                    for (int s = presentSlots.nextSetBit(0); s >= 0; s = presentSlots.nextSetBit(s + 1)) {
                        if (!parentRegion.containsKey(s)) {
                            slotsToRead.set(s);
                        }
                    }
                    slotsToRead.and(presentSlots);
                } else {
                    slotsToRead = presentSlots;
                }

                // Check if header + dirty slots resulted in zero slot reads and same present set
                Map<Integer, AnvilRegionReader.ChunkEntry> readMap;
                if (slotsToRead.isEmpty()) {
                    readMap = Collections.emptyMap();
                } else {
                    AnvilRegionReader.ReadResult rr = AnvilRegionReader.readChunks(sf.absPath(), slotsToRead);
                    readMap = rr.chunks();
                    newHeader = rr.header();
                    presentSlots = rr.presentSlots();
                }

                nextScanCache.put(rel, new CachedEntry(sf.mtimeMillis(), sf.size(), newHeader));

                // Carry forward unchanged parent chunks still present on disk
                for (Map.Entry<Integer, ChunkRef> pe : parentRegion.entrySet()) {
                    int slot = pe.getKey();
                    if (!presentSlots.get(slot)) {
                        deletedChunks++;
                        if (!isCheckpoint) {
                            chunkDeltaRows.add(new Object[]{rel, slot, 1, null, 0, 0});
                        }
                    } else if (!readMap.containsKey(slot)) {
                        ChunkRef ref = pe.getValue();
                        currentState.putChunk(rel, slot, ref);
                        if (isCheckpoint) {
                            chunkDeltaRows.add(new Object[]{rel, slot, 0, ref.hash().bytes(), ref.origCodec(), ref.timestamp()});
                        }
                    }
                }

                boolean terrain = "region".equals(WorldLayoutScanner.extractRegionType(rel));
                // Hash and store newly read chunks
                for (AnvilRegionReader.ChunkEntry ce : readMap.values()) {
                    readChunks++;
                    rawBytesProcessed += ce.rawBytes().length;
                    ByteArrayKey hash = SqliteBlobStore.sha256(ce.rawBytes());
                    boolean isNewBlob = sizes.isNew(hash, ce.rawBytes().length);
                    if (isNewBlob) {
                        SqliteBlobStore.EncodedBlob enc = SqliteBlobStore.encode(ce.rawBytes(), options.zstdLevel());
                        newBlobs.add(enc);
                        newBlobsStored++;
                        newStoredBytes += enc.storedSize();
                    } else {
                        dedupedChunks++;
                    }
                    if (terrain) starts.collect(rel, ce.slotIndex(), hash, ce.rawBytes());
                    ChunkRef curRef = new ChunkRef(hash, ce.origCodec(), ce.timestamp());
                    currentState.putChunk(rel, ce.slotIndex(), curRef);

                    ChunkRef prevRef = parentRegion.get(ce.slotIndex());
                    boolean contentChanged = prevRef == null || !prevRef.hash().equals(curRef.hash())
                            || prevRef.origCodec() != curRef.origCodec();
                    boolean metaChanged = prevRef == null || prevRef.timestamp() != curRef.timestamp();
                    if (contentChanged) {
                        changedChunks++;
                    }
                    if (isCheckpoint || contentChanged || metaChanged) {
                        chunkDeltaRows.add(new Object[]{rel, ce.slotIndex(), 0, curRef.hash().bytes(), curRef.origCodec(), curRef.timestamp()});
                    }
                }
            }

            // Deleted region files
            for (Map.Entry<String, Map<Integer, ChunkRef>> re : parentState.chunks.entrySet()) {
                if (!seenRegions.contains(re.getKey())) {
                    for (int slot : re.getValue().keySet()) {
                        deletedChunks++;
                        if (!isCheckpoint) {
                            chunkDeltaRows.add(new Object[]{re.getKey(), slot, 1, null, 0, 0});
                        }
                    }
                }
            }

            // 3. Compute strong snapshot identity metadata
            String contentHash = computeContentHash(currentState);
            long logicalBytes = 0L;
            long chunkCount = 0L;
            for (FileRef fr : currentState.files.values()) {
                logicalBytes += fr.fileSize();
            }
            for (Map<Integer, ChunkRef> m : currentState.chunks.values()) {
                chunkCount += m.size();
                if (parentBytes == 0) {
                    for (ChunkRef cr : m.values()) logicalBytes += sizes.require(cr.hash());
                }
            }
            if (parentBytes > 0) {
                logicalBytes += parentBytes;
                for (FileRef fr : parentState.files.values()) logicalBytes -= fr.fileSize();
                for (var row : chunkDeltaRows) {
                    String path = (String) row[0];
                    int slot = (Integer) row[1];
                    var old = parentState.chunks.getOrDefault(path, Map.of()).get(slot);
                    var nowRef = currentState.chunks.getOrDefault(path, Map.of()).get(slot);
                    if (old != null && nowRef != null && old.hash().equals(nowRef.hash())) continue;
                    if (old != null) logicalBytes -= sizes.require(old.hash());
                    if (nowRef != null) logicalBytes += sizes.require(nowRef.hash());
                }
            }
            int playerCount = 0;
            for (String f : currentState.files.keySet()) {
                if ((f.startsWith("players/data/") || f.startsWith("playerdata/")) && f.endsWith(".dat")) {
                    playerCount++;
                }
            }
            String hotspotSummary = computeHotspotSummary(chunkDeltaRows, isCheckpoint ? parentState : null);

            // 4. Single atomic SQLite transaction to commit snapshot
            long durationMs = System.currentTimeMillis() - startMs;
            Map<String, Object> statsMap = new LinkedHashMap<>();
            statsMap.put("totalMcaFiles", totalMca);
            statsMap.put("skippedMcaFiles", skippedMca);
            statsMap.put("readChunks", readChunks);
            statsMap.put("changedChunks", changedChunks);
            statsMap.put("deletedChunks", deletedChunks);
            statsMap.put("dedupedChunks", dedupedChunks);
            statsMap.put("totalRegularFiles", totalReg);
            statsMap.put("skippedRegularFiles", skippedReg);
            statsMap.put("changedRegularFiles", changedReg);
            statsMap.put("deletedRegularFiles", deletedReg);
            statsMap.put("rawBytesProcessed", rawBytesProcessed);
            statsMap.put("newBlobsStored", newBlobsStored);
            statsMap.put("newStoredBytes", newStoredBytes);
            statsMap.put("durationMillis", durationMs);
            statsMap.put("blobIndexProbes", sizes.probes);
            statsMap.put("blobIndexLoaded", sizes.index != null);
            String statsJson = GSON.toJson(statsMap);

            long snapshotId;
            prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO snapshots(uuid, parent_id, branch, created_at, trigger_reason, message, status, is_checkpoint, stats_json, env_manifest,
                                          content_hash, logical_bytes, chunk_count, player_count, hotspot_summary)
                    VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, snapUuid);
                if (parentId == null) {
                    ps.setNull(2, Types.INTEGER);
                } else {
                    ps.setLong(2, parentId);
                }
                ps.setString(3, branch);
                ps.setLong(4, now);
                ps.setString(5, options.triggerReason());
                ps.setString(6, options.message());
                ps.setInt(7, isCheckpoint ? 1 : 0);
                ps.setString(8, statsJson);
                ps.setString(9, manifest.toJson());
                ps.setString(10, contentHash);
                ps.setLong(11, logicalBytes);
                ps.setLong(12, chunkCount);
                ps.setInt(13, playerCount);
                ps.setString(14, hotspotSummary);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new SQLException("Failed to obtain generated snapshot ID");
                    }
                    snapshotId = keys.getLong(1);
                }
            }

            if (!newBlobs.isEmpty()) {
                // Blobs are keyed by their hash in a WITHOUT ROWID table. Visit B-tree pages in key order.
                newBlobs.sort(java.util.Comparator.comparing(SqliteBlobStore.EncodedBlob::hash));
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT OR IGNORE INTO blobs(hash, raw_size, stored_size, codec, data) VALUES (?, ?, ?, ?, ?)")) {
                    for (SqliteBlobStore.EncodedBlob enc : newBlobs) {
                        ps.setBytes(1, enc.hash().bytes());
                        ps.setInt(2, enc.rawSize());
                        ps.setInt(3, enc.storedSize());
                        ps.setInt(4, enc.codec());
                        ps.setBytes(5, enc.payload());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }

            starts.flush(conn);
            if (!chunkDeltaRows.isEmpty()) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO chunk_deltas(snapshot_id, region_path, slot_index, deleted, blob_hash, orig_codec, timestamp)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    for (Object[] row : chunkDeltaRows) {
                        ps.setLong(1, snapshotId);
                        ps.setString(2, (String) row[0]);
                        ps.setInt(3, (Integer) row[1]);
                        int del = (Integer) row[2];
                        ps.setInt(4, del);
                        if (del == 1) {
                            ps.setNull(5, Types.BLOB);
                        } else {
                            ps.setBytes(5, (byte[]) row[3]);
                        }
                        ps.setInt(6, (Integer) row[4]);
                        ps.setInt(7, (Integer) row[5]);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }

            if (!fileDeltaRows.isEmpty()) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO file_deltas(snapshot_id, rel_path, deleted, blob_hash, file_size, mtime_millis)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """)) {
                    for (Object[] row : fileDeltaRows) {
                        ps.setLong(1, snapshotId);
                        ps.setString(2, (String) row[0]);
                        int del = (Integer) row[1];
                        ps.setInt(3, del);
                        if (del == 1) {
                            ps.setNull(4, Types.BLOB);
                        } else {
                            ps.setBytes(4, (byte[]) row[2]);
                        }
                        ps.setLong(5, (Long) row[3]);
                        ps.setLong(6, (Long) row[4]);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }

            updateScanCache(conn, branch, scanCache, nextScanCache, useScanCache);

            // Include blob writes and delta inserts in the stored duration. The final log also
            // measures commit + WAL checkpoint, which cannot be known inside this transaction.
            statsMap.put("durationMillis", System.currentTimeMillis() - startMs);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE snapshots SET status = 'COMMITTED', stats_json = ? WHERE id = ?")) {
                ps.setString(1, GSON.toJson(statsMap));
                ps.setLong(2, snapshotId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO branches(name, head_snapshot, created_at, description)
                    VALUES (?, ?, ?, '')
                    ON CONFLICT(name) DO UPDATE SET head_snapshot = excluded.head_snapshot
                    """)) {
                ps.setString(1, branch);
                ps.setLong(2, snapshotId);
                ps.setLong(3, now);
                ps.executeUpdate();
            }

            conn.commit();
            invalidateAggregates();
            conn.setAutoCommit(prevAutoCommit);
            db.checkpointWal();

            return new BackupResult(snapshotId, snapUuid, branch, isCheckpoint,
                    System.currentTimeMillis() - startMs,
                    totalMca, skippedMca, readChunks, changedChunks, deletedChunks, dedupedChunks,
                    totalReg, skippedReg, changedReg, deletedReg,
                    rawBytesProcessed, newBlobsStored, newStoredBytes);
        } catch (SQLException e) {
            try {
                conn.rollback();
                conn.setAutoCommit(prevAutoCommit);
            } catch (SQLException ignored) {
            }
            throw new IOException("Backup transaction failed on branch " + branch, e);
        } catch (IOException | RuntimeException e) {
            try {
                conn.rollback();
                conn.setAutoCommit(prevAutoCommit);
            } catch (SQLException ignored) {
            }
            throw e;
        }
    }

    public synchronized RestoreResult restore(String snapshotRef, Path targetDir, EnvironmentManifest currentEnv)
            throws IOException {
        return restore(snapshotRef, targetDir, currentEnv, false);
    }

    public synchronized RestoreResult restore(String snapshotRef, Path targetDir, EnvironmentManifest currentEnv, boolean force)
            throws IOException {
        return restoreFiltered(snapshotRef,targetDir,currentEnv,force,Map.of());
    }

    private RestoreResult restoreFiltered(String snapshotRef, Path targetDir, EnvironmentManifest currentEnv,
                                          boolean force, Map<String,java.util.Set<Integer>> omitted) throws IOException {
        long start = System.currentTimeMillis();
        SnapshotInfo info = resolveSnapshotInfo(snapshotRef);
        Path normTarget = targetDir.toAbsolutePath().normalize();

        if (Files.exists(normTarget)) {
            try (var stream = Files.list(normTarget)) {
                if (stream.findAny().isPresent() && !force) {
                    throw new IOException("Target directory is not empty: " + normTarget + " (use --force to overwrite)");
                }
            }
        }
        Files.createDirectories(normTarget);

        SnapshotState state = resolveSnapshotState(info.id());
        long totalRawBytes = 0;

        // 1. Restore regular files
        for (Map.Entry<String, FileRef> e : state.files.entrySet()) {
            byte[] data = blobStore.get(e.getValue().hash());
            totalRawBytes += data.length;
            Path out = normTarget.resolve(e.getKey());
            if (out.getParent() != null) {
                Files.createDirectories(out.getParent());
            }
            Files.write(out, data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        }

        // 2. Restore .mca / .mcc region files
        long restoredChunks = 0;
        int writtenRegions = 0;
        for (Map.Entry<String, Map<Integer, ChunkRef>> re : state.chunks.entrySet()) {
            Path outMca = normTarget.resolve(re.getKey());
            Map<Integer, AnvilRegionReader.ChunkEntry> entries = new HashMap<>(re.getValue().size() * 2);
            for (Map.Entry<Integer, ChunkRef> ce : re.getValue().entrySet()) {
                if (omitted.getOrDefault(re.getKey(), java.util.Set.of()).contains(ce.getKey())) continue;
                ChunkRef ref = ce.getValue();
                byte[] raw = blobStore.get(ref.hash());
                totalRawBytes += raw.length;
                entries.put(ce.getKey(), new AnvilRegionReader.ChunkEntry(ce.getKey(), ref.origCodec(), ref.timestamp(), raw));
                restoredChunks++;
            }
            if (!entries.isEmpty()) {
                AnvilRegionWriter.writeRegion(outMca, entries);
                writtenRegions++;
            }
        }

        EnvironmentManifest.EnvironmentDiff envDiff = currentEnv == null
                ? EnvironmentManifest.EnvironmentDiff.empty()
                : info.envManifest().diffAgainst(currentEnv);

        return new RestoreResult(info.id(), info.uuid(), normTarget,
                restoredChunks, writtenRegions, state.files.size(),
                totalRawBytes, System.currentTimeMillis() - start, envDiff);
    }

    public synchronized DiffResult diff(String refA, String refB) throws IOException {
        SnapshotInfo infoA = resolveSnapshotInfo(refA);
        SnapshotInfo infoB = resolveSnapshotInfo(refB);
        SnapshotState stateA = viewState(infoA.id());
        SnapshotState stateB = viewState(infoB.id());

        Map<String, long[]> dimCounts = new TreeMap<>();
        Set<String> allRegions = new HashSet<>(stateA.chunks.keySet());
        allRegions.addAll(stateB.chunks.keySet());

        for (String region : allRegions) {
            String dim = WorldLayoutScanner.extractDimensionLabel(region);
            long[] counts = dimCounts.computeIfAbsent(dim, k -> new long[3]); // [added, modified, deleted]
            Map<Integer, ChunkRef> mapA = stateA.chunks.getOrDefault(region, Collections.emptyMap());
            Map<Integer, ChunkRef> mapB = stateB.chunks.getOrDefault(region, Collections.emptyMap());
            for (Map.Entry<Integer, ChunkRef> e : mapB.entrySet()) {
                ChunkRef prev = mapA.get(e.getKey());
                if (prev == null) {
                    counts[0]++;
                } else if (!prev.hash().equals(e.getValue().hash())) {
                    counts[1]++;
                }
            }
            for (Integer slot : mapA.keySet()) {
                if (!mapB.containsKey(slot)) {
                    counts[2]++;
                }
            }
        }

        Map<String, DiffResult.DimensionChunkDiff> dimDiffs = new LinkedHashMap<>();
        for (Map.Entry<String, long[]> e : dimCounts.entrySet()) {
            long[] c = e.getValue();
            if (c[0] + c[1] + c[2] > 0) {
                dimDiffs.put(e.getKey(), new DiffResult.DimensionChunkDiff(c[0], c[1], c[2]));
            }
        }

        List<String> addedFiles = new ArrayList<>();
        List<String> modifiedFiles = new ArrayList<>();
        List<String> deletedFiles = new ArrayList<>();
        Set<String> allFiles = new TreeSet<>(stateA.files.keySet());
        allFiles.addAll(stateB.files.keySet());
        for (String path : allFiles) {
            FileRef a = stateA.files.get(path);
            FileRef b = stateB.files.get(path);
            if (a == null) {
                addedFiles.add(path);
            } else if (b == null) {
                deletedFiles.add(path);
            } else if (!a.hash().equals(b.hash())) {
                modifiedFiles.add(path);
            }
        }

        return new DiffResult(infoA.id(), infoB.id(), dimDiffs, addedFiles, modifiedFiles, deletedFiles,
                infoA.envManifest().diffAgainst(infoB.envManifest()));
    }

    public synchronized BranchInfo createBranch(String name, String fromRef, String description) throws IOException {
        invalidateAggregates();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Branch name must not be blank");
        }
        Long headId = null;
        if (fromRef != null && !fromRef.isBlank()) {
            headId = resolveSnapshotInfo(fromRef).id();
        }
        long now = System.currentTimeMillis();
        String desc = description == null ? "" : description;
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO branches(name, head_snapshot, created_at, description) VALUES (?, ?, ?, ?)")) {
            ps.setString(1, name);
            if (headId == null) {
                ps.setNull(2, Types.INTEGER);
            } else {
                ps.setLong(2, headId);
            }
            ps.setLong(3, now);
            ps.setString(4, desc);
            ps.executeUpdate();
            return new BranchInfo(name, headId, now, desc);
        } catch (SQLException e) {
            throw new IOException("Failed to create branch '" + name + "': " + e.getMessage(), e);
        }
    }

    public synchronized List<BranchInfo> listBranches() throws IOException {
        List<BranchInfo> out = new ArrayList<>();
        try (Statement st = db.connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT name, head_snapshot, created_at, description FROM branches ORDER BY name")) {
            while (rs.next()) {
                Long head = rs.getObject(2) == null ? null : rs.getLong(2);
                out.add(new BranchInfo(rs.getString(1), head, rs.getLong(3), rs.getString(4)));
            }
            return out;
        } catch (SQLException e) {
            throw new IOException("Failed to list branches", e);
        }
    }

    public synchronized List<SnapshotInfo> listSnapshots(String branch, int limit) throws IOException {
        List<SnapshotInfo> out = new ArrayList<>();
        int lim = limit <= 0 ? 100 : limit;
        String cols = "id, uuid, parent_id, branch, created_at, trigger_reason, message, is_checkpoint, stats_json, env_manifest, content_hash, logical_bytes, chunk_count, player_count, hotspot_summary";
        String sql = branch == null || branch.isBlank()
                ? "SELECT " + cols + " FROM snapshots WHERE status='COMMITTED' ORDER BY id DESC LIMIT ?"
                : "SELECT " + cols + " FROM snapshots WHERE status='COMMITTED' AND branch=? ORDER BY id DESC LIMIT ?";
        try {
            Map<Long, List<String>> tagsBySnap = loadTagsBySnapshot();
            try (PreparedStatement ps = db.connection().prepareStatement(sql)) {
                if (branch == null || branch.isBlank()) {
                    ps.setInt(1, lim);
                } else {
                    ps.setString(1, branch);
                    ps.setInt(2, lim);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long id = rs.getLong(1);
                        out.add(readSnapshotInfo(rs, tagsBySnap.getOrDefault(id, List.of())));
                    }
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IOException("Failed to list snapshots", e);
        }
    }

    public synchronized VerifyReport verify(String optionalSnapshotRef) throws IOException {
        if (optionalSnapshotRef == null || optionalSnapshotRef.isBlank()) {
            return blobStore.verifyAll();
        }
        SnapshotInfo info = resolveSnapshotInfo(optionalSnapshotRef);
        SnapshotState state = resolveSnapshotState(info.id());
        Set<ByteArrayKey> hashes = new HashSet<>();
        for (FileRef ref : state.files.values()) {
            hashes.add(ref.hash());
        }
        for (Map<Integer, ChunkRef> m : state.chunks.values()) {
            for (ChunkRef ref : m.values()) {
                hashes.add(ref.hash());
            }
        }
        return blobStore.verifyHashes(hashes);
    }

    // A child delta overrides its parent, including deletions. When bypassing the
    // parent, copy only missing keys. A checkpoint already has a complete state.
    private static void inheritDeltas(Connection conn, long parent, long child, boolean checkpoint) throws SQLException {
        for (String sql : List.of("""
                INSERT INTO chunk_deltas(snapshot_id, region_path, slot_index, deleted, blob_hash, orig_codec, timestamp)
                SELECT ?, region_path, slot_index, deleted, blob_hash, orig_codec, timestamp
                FROM chunk_deltas WHERE snapshot_id = ?
                ON CONFLICT(snapshot_id, region_path, slot_index) DO NOTHING
                """, """
                INSERT INTO file_deltas(snapshot_id, rel_path, deleted, blob_hash, file_size, mtime_millis)
                SELECT ?, rel_path, deleted, blob_hash, file_size, mtime_millis
                FROM file_deltas WHERE snapshot_id = ?
                ON CONFLICT(snapshot_id, rel_path) DO NOTHING
                """)) {
            try (PreparedStatement copy = conn.prepareStatement(sql)) {
                copy.setLong(1, child);
                copy.setLong(2, parent);
                copy.executeUpdate();
            }
        }
        if (checkpoint) {
            // Only a complete baseline can discard tombstones. Keep them in all other deltas.
            for (String table : List.of("chunk_deltas", "file_deltas")) {
                try (PreparedStatement clean = conn.prepareStatement(
                        "DELETE FROM " + table + " WHERE snapshot_id = ? AND deleted = 1")) {
                    clean.setLong(1, child);
                    clean.executeUpdate();
                }
            }
        }
    }

    public synchronized void deleteSnapshot(String snapshotRef) throws IOException {
        SnapshotInfo target = resolveSnapshotInfo(snapshotRef);
        Connection conn = db.connection();
        boolean prevAutoCommit = true;
        try {
            prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);

            List<Long> dependent = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM snapshots WHERE parent_id = ? AND is_checkpoint = 0")) {
                ps.setLong(1, target.id());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) dependent.add(rs.getLong(1));
                }
            }
            boolean baseline = target.isCheckpoint() || target.parentId() == null;
            for (long child : dependent) inheritDeltas(conn, target.id(), child, baseline);
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE snapshots SET parent_id = ?, is_checkpoint = MAX(is_checkpoint, ?)
                    WHERE parent_id = ?
                    """)) {
                upd.setObject(1, target.parentId());
                upd.setInt(2, baseline ? 1 : 0);
                upd.setLong(3, target.id());
                upd.executeUpdate();
            }

            // An ancestor deletion does not change the resolved head. Only invalidate
            // branches actually moving back, including branches forked at this snapshot.
            try (PreparedStatement clear = conn.prepareStatement("""
                    DELETE FROM scan_cache WHERE branch IN (SELECT name FROM branches WHERE head_snapshot = ?)
                    """)) {
                clear.setLong(1, target.id());
                clear.executeUpdate();
            }

            // Re-point any branch whose head was target
            try (PreparedStatement updBranch = conn.prepareStatement(
                    "UPDATE branches SET head_snapshot = ? WHERE head_snapshot = ?")) {
                if (target.parentId() == null) {
                    updBranch.setNull(1, Types.INTEGER);
                } else {
                    updBranch.setLong(1, target.parentId());
                }
                updBranch.setLong(2, target.id());
                updBranch.executeUpdate();
            }

            // Delete target snapshot (cascades its deltas)
            try (PreparedStatement delSnap = conn.prepareStatement("DELETE FROM snapshots WHERE id = ?")) {
                delSnap.setLong(1, target.id());
                delSnap.executeUpdate();
            }

            conn.commit();
            invalidateAggregates();
            conn.setAutoCommit(prevAutoCommit);
        } catch (SQLException e) {
            try {
                conn.rollback();
                conn.setAutoCommit(prevAutoCommit);
            } catch (SQLException ignored) {
            }
            throw new IOException("Failed to delete snapshot " + snapshotRef, e);
        }
    }

    public synchronized GcStats gc(boolean vacuum) throws IOException {
        return gc(vacuum ? SqliteBlobStore.Compaction.FULL : SqliteBlobStore.Compaction.INCREMENTAL);
    }

    public synchronized GcStats gcAfterPrune(boolean compact) throws IOException {
        return gc(compact ? SqliteBlobStore.Compaction.INCREMENTAL : SqliteBlobStore.Compaction.REUSE);
    }

    private GcStats gc(SqliteBlobStore.Compaction compaction) throws IOException {
        Set<ByteArrayKey> reachable = new HashSet<>();
        try (Statement st = db.connection().createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT DISTINCT blob_hash FROM chunk_deltas WHERE blob_hash IS NOT NULL")) {
                while (rs.next()) {
                    reachable.add(new ByteArrayKey(rs.getBytes(1)));
                }
            }
            try (ResultSet rs = st.executeQuery("SELECT DISTINCT blob_hash FROM file_deltas WHERE blob_hash IS NOT NULL")) {
                while (rs.next()) {
                    reachable.add(new ByteArrayKey(rs.getBytes(1)));
                }
            }
        } catch (SQLException e) {
            throw new IOException("Failed to collect reachable blob hashes for GC", e);
        }
        invalidateAggregates();
        return blobStore.deleteUnreferenced(reachable, compaction);
    }

    public synchronized int pruneBranch(String branch, int keepLatest) throws IOException {
        if (keepLatest <= 0) return 0;
        List<SnapshotInfo> list = listSnapshots(branch, 10000);
        if (list.size() <= keepLatest) {
            return 0;
        }
        int deleted = 0;
        // Delete oldest first
        for (int i = list.size() - 1; i >= keepLatest; i--) {
            deleteSnapshot(String.valueOf(list.get(i).id()));
            deleted++;
        }
        return deleted;
    }

    public synchronized RepositoryStats stats() throws IOException {
        RepositoryStats hit = (RepositoryStats) cachedView("stats");
        if (hit != null) return new RepositoryStats(hit.snapshotCount(), hit.branchCount(), hit.uniqueBlobs(),
                hit.totalRawBytes(), hit.totalStoredBytes(), db.dbFileBytes(), db.walFileBytes(),
                hit.latestChunkCountsByDimension());
        try (Statement st = db.connection().createStatement()) {
            long snapCount = queryLong(st, "SELECT COUNT(*) FROM snapshots WHERE status='COMMITTED'");
            long branchCount = queryLong(st, "SELECT COUNT(*) FROM branches");
            Map<String, Long> dimChunks = new TreeMap<>();
            long latest = queryLong(st, "SELECT COALESCE(MAX(id),0) FROM snapshots WHERE status='COMMITTED'");
            long version = externalVersion;
            BlobSizeIndex sizes = null;
            if (latest != 0) {
                var index = indexedMap(latest, true);
                index.map().countAll(dimChunks);
                sizes = index.sizes();
            }
            boolean stable = viewBudget == 0 || queryLong(st, "PRAGMA data_version") == version;
            long uniqueBlobs, rawBytes, storedBytes;
            if (stable && sizes != null) {
                uniqueBlobs = sizes.count();
                rawBytes = sizes.rawBytes();
                storedBytes = sizes.storedBytes();
            } else {
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*), COALESCE(SUM(raw_size),0), COALESCE(SUM(stored_size),0) FROM blobs")) {
                    rs.next();
                    uniqueBlobs = rs.getLong(1);
                    rawBytes = rs.getLong(2);
                    storedBytes = rs.getLong(3);
                }
            }
            var stats = new RepositoryStats(snapCount, branchCount, uniqueBlobs, rawBytes, storedBytes,
                    db.dbFileBytes(), db.walFileBytes(), Collections.unmodifiableMap(dimChunks));
            return stable ? retainView("stats", stats, 256L + 256L * dimChunks.size()) : stats;
        } catch (SQLException e) {
            throw new IOException("Failed to compute repository stats", e);
        }
    }

    public synchronized SnapshotInfo resolveSnapshotInfo(String ref) throws IOException {
        if (ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("Snapshot reference must not be blank");
        }
        String trimmed = ref.trim();
        String cols = "id, uuid, parent_id, branch, created_at, trigger_reason, message, is_checkpoint, stats_json, env_manifest, content_hash, logical_bytes, chunk_count, player_count, hotspot_summary";
        try {
            Map<Long, List<String>> tagsBySnap = loadTagsBySnapshot();
            // 1. Numeric ID
            if (trimmed.matches("\\d+")) {
                long id = Long.parseLong(trimmed);
                try (PreparedStatement ps = db.connection().prepareStatement(
                        "SELECT " + cols + " FROM snapshots WHERE id=? AND status='COMMITTED'")) {
                    ps.setLong(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) return readSnapshotInfo(rs, tagsBySnap.getOrDefault(id, List.of()));
                    }
                }
            }
            // 2. Tag name
            try (PreparedStatement ps = db.connection().prepareStatement(
                    "SELECT s." + cols.replace(", ", ", s.") + " FROM tags t JOIN snapshots s ON s.id = t.snapshot_id WHERE t.name=? AND s.status='COMMITTED'")) {
                ps.setString(1, trimmed);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long id = rs.getLong(1);
                        return readSnapshotInfo(rs, tagsBySnap.getOrDefault(id, List.of()));
                    }
                }
            }
            // 3. Branch head
            Long branchHead = findBranchHead(trimmed);
            if (branchHead != null) {
                try (PreparedStatement ps = db.connection().prepareStatement(
                        "SELECT " + cols + " FROM snapshots WHERE id=? AND status='COMMITTED'")) {
                    ps.setLong(1, branchHead);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) return readSnapshotInfo(rs, tagsBySnap.getOrDefault(branchHead, List.of()));
                    }
                }
            }
            // 4. UUID or content_hash prefix
            try (PreparedStatement ps = db.connection().prepareStatement(
                    "SELECT " + cols + " FROM snapshots WHERE (uuid LIKE ? OR content_hash LIKE ?) AND status='COMMITTED' ORDER BY id DESC LIMIT 2")) {
                ps.setString(1, trimmed + "%");
                ps.setString(2, trimmed.toLowerCase(Locale.ROOT) + "%");
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long id = rs.getLong(1);
                        SnapshotInfo first = readSnapshotInfo(rs, tagsBySnap.getOrDefault(id, List.of()));
                        if (rs.next()) {
                            throw new IOException("Ambiguous snapshot prefix: " + trimmed);
                        }
                        return first;
                    }
                }
            }
        } catch (SQLException e) {
            throw new IOException("Failed to resolve snapshot reference '" + ref + "'", e);
        }
        throw new IOException("Snapshot not found: " + ref);
    }

    // ==================== Tags ====================

    public synchronized TagInfo createTag(String tagName, String snapshotRef, String note) throws IOException {
        if (tagName == null || tagName.isBlank()) {
            throw new IllegalArgumentException("Tag name must not be blank");
        }
        SnapshotInfo snap = resolveSnapshotInfo(snapshotRef);
        long now = System.currentTimeMillis();
        String safeNote = note == null ? "" : note;
        try (PreparedStatement ps = db.connection().prepareStatement("""
                INSERT INTO tags(name, snapshot_id, created_at, note) VALUES (?, ?, ?, ?)
                ON CONFLICT(name) DO UPDATE SET snapshot_id=excluded.snapshot_id, created_at=excluded.created_at, note=excluded.note
                """)) {
            ps.setString(1, tagName.trim());
            ps.setLong(2, snap.id());
            ps.setLong(3, now);
            ps.setString(4, safeNote);
            ps.executeUpdate();
            return new TagInfo(tagName.trim(), snap.id(), now, safeNote);
        } catch (SQLException e) {
            throw new IOException("Failed to create tag '" + tagName + "'", e);
        }
    }

    public synchronized boolean deleteTag(String tagName) throws IOException {
        try (PreparedStatement ps = db.connection().prepareStatement("DELETE FROM tags WHERE name = ?")) {
            ps.setString(1, tagName.trim());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IOException("Failed to delete tag '" + tagName + "'", e);
        }
    }

    public synchronized List<TagInfo> listTags() throws IOException {
        List<TagInfo> out = new ArrayList<>();
        try (Statement st = db.connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT name, snapshot_id, created_at, note FROM tags ORDER BY created_at DESC")) {
            while (rs.next()) {
                out.add(new TagInfo(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getString(4)));
            }
            return out;
        } catch (SQLException e) {
            throw new IOException("Failed to list tags", e);
        }
    }

    // ==================== GFS Retention Policy ====================

    public synchronized int pruneWithPolicy(String branch, RetentionPolicy policy) throws IOException {
        if (policy == null || policy.isUnlimited()) return 0;
        return pruneBatch(branch, policy, 0, Integer.MAX_VALUE, () -> true);
    }

    /** Limit automatic work and yield between independent transactions when the server becomes active. */
    public synchronized int pruneBatch(String branch, RetentionPolicy policy, int cap, int limit,
                                       java.util.function.BooleanSupplier allowed) throws IOException {
        if (limit <= 0 || (policy.isUnlimited() && cap <= 0) || !allowed.getAsBoolean()) return 0;
        List<SnapshotInfo> snaps = listSnapshots(branch, 10000);
        if (snaps.isEmpty()) {
            return 0;
        }
        Set<Long> keep = new HashSet<>();
        // Always keep branch head (snaps.get(0) is newest) and tagged snapshots
        keep.add(snaps.get(0).id());
        for (SnapshotInfo s : snaps) {
            if (!s.tags().isEmpty()) {
                keep.add(s.id());
            }
        }
        for (var branchInfo : listBranches()) {
            if (branchInfo.headSnapshotId() != null) keep.add(branchInfo.headSnapshotId());
        }
        var protectedIds = Set.copyOf(keep);
        // Keep N latest
        for (int i = 0; i < Math.min(policy.keepLatest(), snaps.size()); i++) {
            keep.add(snaps.get(i).id());
        }
        // Time-bucket retention (PBS / PrimeBackup style)
        Set<String> hourlyBuckets = new HashSet<>();
        Set<String> dailyBuckets = new HashSet<>();
        Set<String> weeklyBuckets = new HashSet<>();
        WeekFields wf = WeekFields.ISO;
        for (SnapshotInfo s : snaps) {
            ZonedDateTime dt = Instant.ofEpochMilli(s.createdAtMillis()).atZone(ZoneOffset.UTC);
            String hourKey = dt.getYear() + "-" + dt.getDayOfYear() + "-" + dt.getHour();
            String dayKey = dt.getYear() + "-" + dt.getDayOfYear();
            String weekKey = dt.get(wf.weekBasedYear()) + "-W" + dt.get(wf.weekOfWeekBasedYear());
            if (hourlyBuckets.size() < policy.keepHourly() && hourlyBuckets.add(hourKey)) {
                keep.add(s.id());
            }
            if (dailyBuckets.size() < policy.keepDaily() && dailyBuckets.add(dayKey)) {
                keep.add(s.id());
            }
            if (weeklyBuckets.size() < policy.keepWeekly() && weeklyBuckets.add(weekKey)) {
                keep.add(s.id());
            }
        }
        int deleted = 0;
        // Collapse a consecutive run from newest to oldest. Copy a large baseline only once.
        for (int i = 0; i < snaps.size() && deleted < limit; i++) {
            SnapshotInfo s = snaps.get(i);
            if (protectedIds.contains(s.id())) continue;
            if ((cap > 0 && i >= cap) || (!policy.isUnlimited() && !keep.contains(s.id()))) {
                if (!allowed.getAsBoolean()) break;
                deleteSnapshot(String.valueOf(s.id()));
                deleted++;
            }
        }
        return deleted;
    }

    // ==================== Chunk Inspection, Diff & Extraction APIs ====================

    public synchronized List<DimensionInfo> listDimensions(String snapshotRef) throws IOException {
        long id = resolveSnapshotInfo(snapshotRef).id();
        var map = (MapSnapshot) cachedView(new MapView(id));
        if (map != null) {
            var hit = map.cachedDimensions();
            if (hit != null) return hit;
        }
        var index = indexedMap(id, false);
        return index.map().dimensions(index.sizes());
    }

    public synchronized List<ChunkSummary> listRegionChunks(String snapshotRef, String dimension) throws IOException {
        var index = indexedMap(resolveSnapshotInfo(snapshotRef).id(), false);
        return index.map().chunks(dimension, index.sizes());
    }

    /** Reuse the map projection. No blob payloads, MCA files or game APIs on this path. */
    public synchronized StructureIndex.Page structures(String ref, String dim, long cursor) throws IOException {
        if (cursor < 0) throw new IllegalArgumentException("无效结构游标");
        long id = resolveSnapshotInfo(ref).id();
        try {
            return StructureIndex.page(db.connection(), (MapSnapshot) cachedView(new MapView(id)), id, dim, cursor);
        } catch (SQLException e) { throw new IOException("读取结构索引失败",e); }
    }

    /** Explicit small backfill only. Never traverse files or index a whole dimension on open. */
    public synchronized StructureIndex.Checked checkStructures(String ref, String dim,
            int x1, int z1, int x2, int z2) throws IOException {
        if (x1 < -1875000 || z1 < -1875000 || x2 >= 1875000 || z2 >= 1875000
                || x2 < x1 || z2 < z1 || (1L+x2-x1)*(1L+z2-z1) > 16)
            throw new IllegalArgumentException("一次最多补查 16 个区块");
        long id = resolveSnapshotInfo(ref).id();
        var batch = new StructureIndex.Batch();
        int chunks = 0;
        long remaining = 8L << 20;
        var conn = db.connection();
        try (var query = conn.prepareStatement("""
                SELECT raw_size,codec,data FROM blobs WHERE hash=? AND raw_size BETWEEN 1 AND ?
                AND stored_size BETWEEN 1 AND 4194304
                """)) {
            for (int rx=x1>>5; rx<=x2>>5; rx++) for (int rz=z1>>5; rz<=z2>>5; rz++) {
                var state = tileState(id,dim,rx*2,rz*2);
                for (var region : state.chunks.entrySet()) {
                    String path = region.getKey();
                    if (!dim.equals(WorldLayoutScanner.extractDimensionLabel(path))
                            || !"region".equals(WorldLayoutScanner.extractRegionType(path))) continue;
                    var coords = AnvilRegionReader.parseRegionCoords(Path.of(path));
                    for (var entry : region.getValue().entrySet()) {
                        int slot = entry.getKey(), x = coords.chunkX(slot), z = coords.chunkZ(slot);
                        if (x < x1 || x > x2 || z < z1 || z > z2) continue;
                        if (chunks >= 16 || remaining == 0) { batch.skipped++; continue; }
                        var hash = entry.getValue().hash();
                        query.setBytes(1,hash.bytes());
                        query.setLong(2,Math.min(remaining, StructureIndex.MAX_BYTES));
                        try (var row = query.executeQuery()) {
                            if (!row.next()) { batch.skipped++; continue; }
                            byte[] raw = SqliteBlobStore.decodeAndVerify(hash,row.getInt(1),row.getInt(2),row.getBytes(3));
                            remaining -= raw.length;
                            chunks++;
                            batch.collect(path,slot,hash,raw);
                        }
                    }
                }
            }
            batch.flush(conn);
            return new StructureIndex.Checked(chunks,batch.skipped,batch.rows.size());
        } catch (SQLException e) { throw new IOException("补查结构失败",e); }
    }

    private record TileRegion(long snapshotId, String dimension, int rx, int rz) {}

    // Four neighboring tiles share one Anvil region. A full world can exceed the entire view
    // budget, so resolve just that region by primary key and cache it independently.
    private SnapshotState tileState(long id, String dim, int tx, int tz) throws IOException {
        if (dim.equals("global") || !dim.contains(":")) return viewState(id);
        var key = new TileRegion(id, dim, tx >> 1, tz >> 1);
        var hit = (SnapshotState) cachedView(key);
        if (hit != null) return hit;
        String modern = WorldLayoutScanner.formatMc263RegionPath(dim, "region", tx * 16, tz * 16);
        String suffix = "region/r." + key.rx + "." + key.rz + ".mca";
        String legacy = switch (dim) {
            case "minecraft:overworld" -> suffix;
            case "minecraft:the_nether" -> "DIM-1/" + suffix;
            case "minecraft:the_end" -> "DIM1/" + suffix;
            default -> modern;
        };
        var full = (SnapshotState) cachedView(id);
        var state = new SnapshotState();
        if (full != null) {
            for (String path : List.of(modern,legacy)) {
                var slots = full.chunks.get(path);
                if (slots != null) state.chunks.put(path, slots);
            }
            return state;
        }
        var conn = db.connection();
        try (var parent = conn.prepareStatement("SELECT parent_id,is_checkpoint FROM snapshots WHERE id=? AND status='COMMITTED'");
             var rows = conn.prepareStatement("""
                    SELECT region_path,slot_index,deleted,blob_hash,orig_codec,timestamp FROM chunk_deltas
                    WHERE snapshot_id=? AND region_path IN (?,?)
                    """)) {
            var chain = new ArrayList<Long>();
            for (long cursor = id; cursor != 0;) {
                chain.add(cursor);
                parent.setLong(1,cursor);
                try (var rs = parent.executeQuery()) {
                    if (!rs.next()) throw new IOException("Incomplete tile snapshot chain");
                    long previous = rs.getBoolean(2) ? 0 : rs.getLong(1);
                    if (previous >= cursor) throw new IOException("Invalid snapshot parent");
                    cursor = previous;
                }
            }
            rows.setString(2,modern);
            rows.setString(3,legacy);
            for (long snapshot : chain.reversed()) {
                rows.setLong(1,snapshot);
                try (var rs = rows.executeQuery()) {
                    while (rs.next()) {
                        String path = rs.getString(1);
                        int slot = rs.getInt(2);
                        if (rs.getBoolean(3)) state.removeChunk(path,slot);
                        else state.putChunk(path,slot,new ChunkRef(new ByteArrayKey(rs.getBytes(4)),rs.getInt(5),rs.getInt(6)));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IOException("Cannot resolve tile region", e);
        }
        long count = state.chunks.values().stream().mapToLong(Map::size).sum();
        return retainView(key,state,1024L + 256L * count);
    }

    // Compare only the intersecting region. Rendering a tile never needs the global blob size index.
    public synchronized Map<Long, ChunkDiffEntry.DiffStatus> tileChanges(
            String refA, String refB, String dimension, int tx, int tz) throws IOException {
        SnapshotState a = tileState(resolveSnapshotInfo(refA).id(), dimension, tx, tz);
        SnapshotState b = tileState(resolveSnapshotInfo(refB).id(), dimension, tx, tz);
        Set<String> paths = new HashSet<>(a.chunks.keySet());
        paths.addAll(b.chunks.keySet());
        Map<Long, ChunkDiffEntry.DiffStatus> changes = new HashMap<>();
        for (String path : paths) {
            if (!dimension.equals(WorldLayoutScanner.extractDimensionLabel(path))
                    || !"region".equals(WorldLayoutScanner.extractRegionType(path))) continue;
            var region = AnvilRegionReader.parseRegionCoords(Path.of(path));
            if (region.regionX() != (tx >> 1) || region.regionZ() != (tz >> 1)) continue;
            var left = a.chunks.getOrDefault(path, Map.of());
            var right = b.chunks.getOrDefault(path, Map.of());
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int cx = tx * 16 + x, cz = tz * 16 + z;
                    int slot = AnvilRegionReader.slotIndex(cx, cz);
                    ChunkRef before = left.get(slot), after = right.get(slot);
                    if (before == after || (before != null && after != null && before.hash().equals(after.hash()))) continue;
                    changes.put(com.forkworld.core.render.ChunkTopDownRenderer.packKey(cx, cz), before == null ? ChunkDiffEntry.DiffStatus.ADDED
                            : after == null ? ChunkDiffEntry.DiffStatus.DELETED : ChunkDiffEntry.DiffStatus.MODIFIED);
                }
            }
        }
        return changes;
    }

    public synchronized List<ChunkDiffEntry> diffDimensionChunks(String refA, String refB, String dimension) throws IOException {
        long idA = resolveSnapshotInfo(refA).id(), idB = resolveSnapshotInfo(refB).id();
        var a = indexedMap(idA, false);
        return a.map().diff(idB == idA ? a.map() : mapView(idB), dimension, a.sizes());
    }

    public synchronized List<ChunkHistoryEntry> getChunkHistory(String dimension, int chunkX, int chunkZ, int limit)
            throws IOException {
        String mc263Path = WorldLayoutScanner.formatMc263RegionPath(dimension, "region", chunkX, chunkZ);
        int slot = AnvilRegionReader.slotIndex(chunkX, chunkZ);
        int lim = limit <= 0 ? 50 : limit;
        List<ChunkHistoryEntry> out = new ArrayList<>();
        String sql = """
                SELECT s.id, s.branch, s.created_at, s.message, cd.deleted, cd.blob_hash, COALESCE(b.raw_size, 0), cd.timestamp
                FROM chunk_deltas cd
                JOIN snapshots s ON s.id = cd.snapshot_id
                LEFT JOIN blobs b ON b.hash = cd.blob_hash
                WHERE cd.region_path = ? AND cd.slot_index = ? AND s.status = 'COMMITTED'
                ORDER BY s.id DESC
                LIMIT ?
                """;
        try (PreparedStatement ps = db.connection().prepareStatement(sql)) {
            ps.setString(1, mc263Path);
            ps.setInt(2, slot);
            ps.setInt(3, lim);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    byte[] h = rs.getBytes(6);
                    String hp = h == null ? "" : new ByteArrayKey(h).toString();
                    out.add(new ChunkHistoryEntry(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4),
                            rs.getInt(5) == 1, hp, rs.getInt(7), rs.getInt(8)));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IOException("Failed to query chunk history for " + dimension + " (" + chunkX + "," + chunkZ + ")", e);
        }
    }

    /** Inspect only the snapshot index. A missing source slot never means delete. */
    public synchronized List<int[]> missingTerrain(String ref, String dimension,
            int x1, int z1, int x2, int z2) throws IOException {
        SnapshotState state = viewState(resolveSnapshotInfo(ref).id());
        List<int[]> missing = new ArrayList<>();
        for (int x = x1; x <= x2; x++) {
            for (int z = z1; z <= z2; z++) {
                String key = WorldLayoutScanner.formatMc263RegionPath(dimension, "region", x, z);
                var slots = state.chunks.get(key);
                if (slots == null || !slots.containsKey(AnvilRegionReader.slotIndex(x, z))) {
                    missing.add(new int[]{x,z});
                }
            }
        }
        // Include legacy dimension paths in one pass, even for a sparse selection.
        if (!missing.isEmpty()) {
            for (var entry : state.chunks.entrySet()) {
                String path = entry.getKey();
                if (!dimension.equals(WorldLayoutScanner.extractDimensionLabel(path))
                        || !"region".equals(WorldLayoutScanner.extractRegionType(path))) continue;
                var rc = AnvilRegionReader.parseRegionCoords(Path.of(path));
                if (rc.regionX() < (x1 >> 5) || rc.regionX() > (x2 >> 5)
                        || rc.regionZ() < (z1 >> 5) || rc.regionZ() > (z2 >> 5)) continue;
                missing.removeIf(pos -> (pos[0] >> 5) == rc.regionX() && (pos[1] >> 5) == rc.regionZ()
                        && entry.getValue().containsKey(AnvilRegionReader.slotIndex(pos[0], pos[1])));
                if (missing.isEmpty()) break;
            }
        }
        return missing;
    }

    @FunctionalInterface
    public interface TerrainConsumer {
        void accept(int x, int z, byte[] raw) throws IOException;
    }

    /** Load only the positions present at preview time, abort before applying any live changes. */
    public synchronized void loadTerrainSelection(String ref, String dimension, int x1, int z1, int x2, int z2,
            List<int[]> missing, TerrainConsumer consumer) throws IOException {
        int skipped = 0;
        for (int x = x1; x <= x2; x++) {
            for (int z = z1; z <= z2; z++) {
                // missingTerrain emits coordinates in this same x-major order.
                if (skipped < missing.size()) {
                    int[] absent = missing.get(skipped);
                    if (x == absent[0] && z == absent[1]) {
                        skipped++;
                        continue;
                    }
                }
                var payload = readChunkRawBytes(ref, "region", dimension, x, z)
                        .orElseThrow(() -> new IOException("Source changed. Preview again."));
                consumer.accept(x, z, payload.rawNbt());
            }
        }
        if (skipped != missing.size()) throw new IOException("Invalid preview coverage");
    }

    public synchronized Optional<ChunkPayload> readChunkRawBytes(
            String snapshotRef, String regionType, String dimension, int chunkX, int chunkZ) throws IOException {
        SnapshotInfo info = resolveSnapshotInfo(snapshotRef);
        SnapshotState state = viewState(info.id());
        int slot = AnvilRegionReader.slotIndex(chunkX, chunkZ);

        // Try MC 26.3 path first, fallback to scanning matching dimension+type
        String primaryPath = WorldLayoutScanner.formatMc263RegionPath(dimension, regionType, chunkX, chunkZ);
        Map<Integer, ChunkRef> map = state.chunks.get(primaryPath);
        String foundPath = primaryPath;
        if (map == null || !map.containsKey(slot)) {
            for (Map.Entry<String, Map<Integer, ChunkRef>> re : state.chunks.entrySet()) {
                String p = re.getKey();
                if (!dimension.equals(WorldLayoutScanner.extractDimensionLabel(p))
                        || !regionType.equals(WorldLayoutScanner.extractRegionType(p))) {
                    continue;
                }
                AnvilRegionReader.RegionCoords rc = AnvilRegionReader.parseRegionCoords(Path.of(p));
                if (rc.regionX() == (chunkX >> 5) && rc.regionZ() == (chunkZ >> 5) && re.getValue().containsKey(slot)) {
                    map = re.getValue();
                    foundPath = p;
                    break;
                }
            }
        }
        if (map == null || !map.containsKey(slot)) {
            return Optional.empty();
        }
        ChunkRef cr = map.get(slot);
        byte[] raw = blobStore.get(cr.hash());
        return Optional.of(new ChunkPayload(raw, cr.origCodec(), cr.timestamp(), foundPath, slot));
    }

    /**
     * Batch-loads raw uncompressed chunk NBTs for a 16x16 chunk tile (fast map tile rendering).
     */
    public Map<Long, byte[]> readTileChunkNbts(
            String snapshotRef, String dimension, int tileX, int tileZ) throws IOException {
        var hashes = terrainHashes(resolveSnapshotInfo(snapshotRef).id(), dimension, tileX, tileZ, false);
        return readTile(hashes, hash -> null, (hash, raw) -> raw, () -> false);
    }

    public Map<Long, ChunkPixels> readTileSurfaces(String ref, String dim, int tx, int tz,
                                                  SurfaceCache cache) throws IOException {
        var hashes = terrainHashes(resolveSnapshotInfo(ref).id(), dim, tx, tz, true);
        return readSurfaces(hashes, dim.equals("minecraft:the_nether"), null, cache);
    }

    public Map<Long, ChunkPixels> readSurfaces(Map<Long, ByteArrayKey> hashes, boolean nether,
                                              Integer ceiling, SurfaceCache cache) throws IOException {
        return readSurfaceBatch(hashes, nether, ceiling, cache, () -> false);
    }

    public Map<Long, ChunkPixels> readSurfaceBatch(Map<Long, ByteArrayKey> hashes, boolean nether,
            Integer ceiling, SurfaceCache cache, java.util.function.BooleanSupplier expired) throws IOException {
        return readTile(hashes, hash -> cache.lookup(hash, nether, ceiling),
                (hash, raw) -> cache.render(hash, nether, ceiling, raw), expired);
    }

    /** Resolve only the core and two one-chunk lighting borders. Region views are immutable. */
    public Map<Long, ByteArrayKey> terrainHashes(long id, String dim, int tx, int tz, boolean borders) throws IOException {
        Map<Long, ByteArrayKey> selected = new TreeMap<>();
        int x0 = tx * 16, z0 = tz * 16;
        for (int edge = 0; edge < (borders ? 3 : 1); edge++) {
            if (edge > 0 && selected.isEmpty()) break;
            int x = edge == 1 ? x0 - 1 : x0, z = edge == 2 ? z0 - 1 : z0;
            SnapshotState state;
            synchronized (this) { state = tileState(id, dim, x >> 4, z >> 4); }
            for (var region : state.chunks.entrySet()) {
                String path = region.getKey();
                if (!dim.equals(WorldLayoutScanner.extractDimensionLabel(path))
                        || !"region".equals(WorldLayoutScanner.extractRegionType(path))) continue;
                var coords = AnvilRegionReader.parseRegionCoords(Path.of(path));
                if (coords.regionX() != (x >> 5) || coords.regionZ() != (z >> 5)) continue;
                for (int cz = z; cz < z + (edge == 2 ? 1 : 16); cz++) {
                    for (int cx = x; cx < x + (edge == 1 ? 1 : 16); cx++) {
                        var ref = region.getValue().get(AnvilRegionReader.slotIndex(cx, cz));
                        if (ref != null) selected.put(((long) cx << 32) | (cz & 0xffffffffL), ref.hash());
                    }
                }
            }
        }
        return selected;
    }

    public record TerrainTile(String dimension, int x, int z) {}

    /** A checkpoint includes all tiles. A delta also invalidates east/south dependent shadows. */
    public Set<TerrainTile> changedTerrainTiles(long id) throws IOException {
        Set<TerrainTile> result = new java.util.LinkedHashSet<>();
        String url = "jdbc:sqlite:" + dbPath().toUri().toASCIIString() + "?mode=ro";
        try (var reader = java.sql.DriverManager.getConnection(url);
             var statement = reader.prepareStatement("SELECT region_path,slot_index FROM chunk_deltas WHERE snapshot_id=?")) {
            statement.setLong(1, id);
            try (var rows = statement.executeQuery()) {
                String path = null, dim = null;
                AnvilRegionReader.RegionCoords region = null;
                while (rows.next()) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("Terrain warmup cancelled");
                    String next = rows.getString(1);
                    if (!next.equals(path)) {
                        path = next;
                        region = "region".equals(WorldLayoutScanner.extractRegionType(path))
                                ? AnvilRegionReader.parseRegionCoords(Path.of(path)) : null;
                        dim = WorldLayoutScanner.extractDimensionLabel(path);
                    }
                    if (region == null) continue;
                    int slot = rows.getInt(2), x = region.chunkX(slot), z = region.chunkZ(slot);
                    result.add(new TerrainTile(dim, x >> 4, z >> 4));
                    if ((x & 15) == 15) result.add(new TerrainTile(dim, (x >> 4) + 1, z >> 4));
                    if ((z & 15) == 15) result.add(new TerrainTile(dim, x >> 4, (z >> 4) + 1));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IOException("Cannot read changed terrain", e);
        }
    }

    private <T> Map<Long, T> readTile(Map<Long, ByteArrayKey> selected,
            java.util.function.Function<ByteArrayKey, T> lookup,
            java.util.function.BiFunction<ByteArrayKey, byte[], T> decode,
            java.util.function.BooleanSupplier expired) throws IOException {
        Map<ByteArrayKey, List<Long>> positions = new LinkedHashMap<>();
        selected.forEach((pos, ref) -> positions.computeIfAbsent(ref, k -> new ArrayList<>()).add(pos));
        Map<Long, T> result = new HashMap<>();
        var iterator = positions.entrySet().iterator();
        // Keep one read-only connection per request and no live JDBC state between HTTP batches.
        Connection reader = null;
        try {
            while (iterator.hasNext()) {
                List<ByteArrayKey> missing = new ArrayList<>(32);
                for (int i = 0; i < 32 && iterator.hasNext(); i++) {
                    var entry = iterator.next();
                    T hit = lookup.apply(entry.getKey());
                    if (hit == null) missing.add(entry.getKey());
                    else for (long key : entry.getValue()) result.put(key, hit);
                }
                if (!missing.isEmpty()) {
                    if (reader == null) {
                        String url = "jdbc:sqlite:" + dbPath().toUri().toASCIIString() + "?mode=ro";
                        reader = java.sql.DriverManager.getConnection(url);
                        reader.setAutoCommit(false);
                    }
                    String sql = "SELECT hash,raw_size,codec,data FROM blobs WHERE hash IN ("
                            + String.join(",", Collections.nCopies(missing.size(), "?")) + ")";
                    try (PreparedStatement query = reader.prepareStatement(sql)) {
                        for (int i = 0; i < missing.size(); i++) query.setBytes(i + 1, missing.get(i).bytes());
                        try (var rows = query.executeQuery()) {
                            int count = 0;
                            while (rows.next()) {
                                var hash = new ByteArrayKey(rows.getBytes(1));
                                byte[] raw = SqliteBlobStore.decodeAndVerify(hash, rows.getInt(2), rows.getInt(3), rows.getBytes(4));
                                T value = decode.apply(hash, raw);
                                for (long key : positions.get(hash)) result.put(key, value);
                                count++;
                            }
                            if (count != missing.size()) throw new IOException("Missing terrain blob, reload snapshot");
                        }
                    }
                }
                if (expired.getAsBoolean()) break;
            }
            return result;
        } catch (SQLException e) {
            throw new IOException("Cannot read terrain tile", e);
        } finally {
            if (reader != null) try { reader.close(); } catch (SQLException ignored) {}
        }
    }

    public record Atlas(String base, String head, String dimension, long from, long to, List<int[]> rows) {}
    public record Zone(int x1,int z1,int x2,int z2,String mode) {
        boolean covers(int x,int z) { return x>=x1 && x<=x2 && z>=z1 && z<=z2; }
    }
    public record Plan(String base,String head,String dimension,List<Zone> zones) {}

    /** Only inspect modern Anvil dimensions. Auxiliary data and ambiguity veto pruning. */
    private final java.util.concurrent.atomic.AtomicBoolean atlasPreview = new java.util.concurrent.atomic.AtomicBoolean();

    /** Materialize immutable refs under the repository lock, then read verified blobs independently.
     * A concurrent GC can invalidate a preview but can never substitute different chunk contents. */
    public Atlas previewAtlas(String from,String to,String dim) throws IOException {
        if (!atlasPreview.compareAndSet(false,true)) throw new IOException("Atlas analysis already running");
        try { return atlas(from,to,dim); }
        finally { atlasPreview.set(false); }
    }

    public Atlas atlas(String from,String to,String dim) throws IOException {
        if (dim==null || !dim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || dim.contains(".."))
            throw new IOException("Invalid dimension");
        SnapshotInfo a,b;
        SnapshotState old,now;
        synchronized (this) {
            a=resolveSnapshotInfo(from);
            b=resolveSnapshotInfo(to);
            if (a.id()>=b.id()) throw new IOException("Expected an earlier baseline");
            if (!a.branch().equals(b.branch())) throw new IOException("Choose snapshots on one branch");
            old=viewState(a.id());
            now=viewState(b.id());
        }
        String url="jdbc:sqlite:"+dbPath().toUri().toASCIIString()+"?mode=ro";
        try (Connection reader=java.sql.DriverManager.getConnection(url);
             PreparedStatement query=reader.prepareStatement("SELECT raw_size,codec,data FROM blobs WHERE hash=?")) {
            return scanAtlas(dim,a,b,old,now,query);
        } catch (SQLException e) { throw new IOException("Atlas read failed",e); }
    }

    private byte[] readVerifiedBlob(PreparedStatement query,ChunkRef ref) throws SQLException,IOException {
        query.setBytes(1,ref.hash().bytes());
        try (var rs=query.executeQuery()) {
            if (!rs.next()) throw new IOException("Snapshot changed or missing blob, repeat analysis");
            return SqliteBlobStore.decodeAndVerify(ref.hash(),rs.getInt(1),rs.getInt(2),rs.getBytes(3));
        }
    }

    private Atlas scanAtlas(String dim, SnapshotInfo a, SnapshotInfo b, SnapshotState old, SnapshotState now,
                            PreparedStatement query) throws IOException,SQLException {
        String root="dimensions/"+dim.replace(':','/')+"/";
        if (old.chunks.keySet().stream().noneMatch(p->p.startsWith(root+"region/r.")))
            throw new IOException("Missing baseline terrain for "+dim);
        List<int[]> rows=new ArrayList<>();
        for (var region:now.chunks.entrySet()) {
            String path=region.getKey();
            if (!path.startsWith(root+"region/r.")) continue;
            var rc=AnvilRegionReader.parseRegionCoords(Path.of(path));
            var prior=old.chunks.getOrDefault(path,Map.of());
            String filename=path.substring(path.lastIndexOf('/')+1);
            var entities=now.chunks.getOrDefault(root+"entities/"+filename,Map.of());
            var poi=now.chunks.getOrDefault(root+"poi/"+filename,Map.of());
            for (var e:region.getValue().entrySet()) {
                int slot=e.getKey(), x=rc.chunkX(slot), z=rc.chunkZ(slot);
                ChunkRef before=prior.get(slot), after=e.getValue();
                int kind=0;
                if (before==null || !before.hash().equals(after.hash())) {
                    byte[] raw=readVerifiedBlob(query,after);
                    byte[] previous=before==null?null:readVerifiedBlob(query,before);
                    try {
                        TerrainProbe p=new TerrainProbe(raw,x,z);
                        if (previous!=null) kind=p.sameBlocks(new TerrainProbe(previous,x,z))?1:2;
                        else if (entities.containsKey(slot)||poi.containsKey(slot)) kind=3;
                        else if (p.blockEntities!=0 || p.inhabited!=0) kind=4;
                        else kind=5;
                    } catch (IOException invalid) { kind=6; }
                }
                if (policies.built(dim,x,z)) kind=7;
                rows.add(new int[]{x,z,kind});
            }
        }
        if(rows.isEmpty()) throw new IOException("No modern region data for "+dim);
        return new Atlas(a.uuid(),b.uuid(),dim,a.id(),b.id(),rows);
    }

    public synchronized RestoreResult exportPlan(String from,String to,Plan plan,Path target) throws IOException {
        if(Files.exists(target) || plan.zones()==null || plan.zones().size()>512)
            throw new IOException("Expected a new directory and at most 512 zones");
        for (Zone zone:plan.zones()) {
            if (zone==null || zone.x1()>zone.x2() || zone.z1()>zone.z2()
                    || !("protect".equals(zone.mode()) || "trim".equals(zone.mode())))
                throw new IOException("Invalid zone");
        }
        Atlas report=atlas(from,to,plan.dimension());
        if(!report.base().equals(plan.base()) || !report.head().equals(plan.head()))
            throw new IOException("Plan belongs to different snapshots");
        Map<String,java.util.Set<Integer>> omitted=new HashMap<>();
        List<Zone> protectedZones=policies.protections(report.dimension());
        for (int[] row:report.rows()) {
            if(row[2]!=5) continue;
            int x=row[0], z=row[1];
            if(policies.built(report.dimension(),x,z) || protectedZones.stream().anyMatch(v -> v.covers(x,z))) continue;
            boolean selected=false;
            for(Zone zone:plan.zones()) {
                if (!zone.covers(x,z)) continue;
                if (!"trim".equals(zone.mode())) { selected=false; break; }
                selected=true;
            }
            if(selected) {
                String path=WorldLayoutScanner.formatMc263RegionPath(report.dimension(),"region",x,z);
                omitted.computeIfAbsent(path,k->new java.util.HashSet<>()).add(AnvilRegionReader.slotIndex(x,z));
            }
        }
        if(omitted.isEmpty()) throw new IOException("No eligible chunks selected");
        Files.createDirectory(target);
        return restoreFiltered(Long.toString(report.to()),target,null,false,omitted);
    }

    // ==================== Pending Hot Ops Queue ====================

    public synchronized long addPendingOp(String opType, String dimension, int chunkX, int chunkZ, String snapshotRef)
            throws IOException {
        try (PreparedStatement ps = db.connection().prepareStatement("""
                INSERT INTO pending_ops(op_type, dimension, chunk_x, chunk_z, snapshot_ref, created_at, status)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING')
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, opType);
            ps.setString(2, dimension);
            ps.setInt(3, chunkX);
            ps.setInt(4, chunkZ);
            if (snapshotRef == null) ps.setNull(5, Types.VARCHAR);
            else ps.setString(5, snapshotRef);
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : -1L;
            }
        } catch (SQLException e) {
            throw new IOException("Failed to enqueue pending op", e);
        }
    }

    public synchronized List<PendingOp> listPendingOps() throws IOException {
        List<PendingOp> out = new ArrayList<>();
        try (Statement st = db.connection().createStatement();
             ResultSet rs = st.executeQuery("""
                     SELECT id, op_type, dimension, chunk_x, chunk_z, snapshot_ref, created_at, status
                     FROM pending_ops WHERE status = 'PENDING' ORDER BY id ASC
                     """)) {
            while (rs.next()) {
                out.add(new PendingOp(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getInt(5), rs.getString(6), rs.getLong(7), rs.getString(8)));
            }
            return out;
        } catch (SQLException e) {
            throw new IOException("Failed to list pending ops", e);
        }
    }

    public synchronized void markPendingOpDone(long opId, String status) throws IOException {
        try (PreparedStatement ps = db.connection().prepareStatement("UPDATE pending_ops SET status = ? WHERE id = ?")) {
            ps.setString(1, status);
            ps.setLong(2, opId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("Failed to update pending op #" + opId, e);
        }
    }

    private SnapshotState resolveSnapshotState(long snapshotId) throws IOException {
        try {
            return resolveSnapshotStateSql(snapshotId);
        } catch (SQLException e) {
            throw new IOException("Failed to resolve snapshot state #" + snapshotId, e);
        }
    }

    private SnapshotState resolveSnapshotStateSql(long snapshotId) throws SQLException {
        // Walk back to the nearest checkpoint (inclusive)
        List<Long> chain = new ArrayList<>();
        Long cur = snapshotId;
        while (cur != null) {
            chain.add(cur);
            try (PreparedStatement ps = db.connection().prepareStatement(
                    "SELECT parent_id, is_checkpoint FROM snapshots WHERE id = ?")) {
                ps.setLong(1, cur);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        break;
                    }
                    boolean isCkpt = rs.getInt(2) == 1;
                    Long parent = rs.getObject(1) == null ? null : rs.getLong(1);
                    if (isCkpt) {
                        break;
                    }
                    cur = parent;
                }
            }
        }
        Collections.reverse(chain);

        SnapshotState state = new SnapshotState();
        try (PreparedStatement psC = db.connection().prepareStatement(
                "SELECT region_path, slot_index, deleted, blob_hash, orig_codec, timestamp FROM chunk_deltas WHERE snapshot_id = ?");
             PreparedStatement psF = db.connection().prepareStatement(
                     "SELECT rel_path, deleted, blob_hash, file_size, mtime_millis FROM file_deltas WHERE snapshot_id = ?")) {
            for (Long id : chain) {
                psC.setLong(1, id);
                try (ResultSet rs = psC.executeQuery()) {
                    while (rs.next()) {
                        String region = rs.getString(1);
                        int slot = rs.getInt(2);
                        boolean del = rs.getInt(3) == 1;
                        if (del) {
                            state.removeChunk(region, slot);
                        } else {
                            state.putChunk(region, slot, new ChunkRef(
                                    new ByteArrayKey(rs.getBytes(4)),
                                    rs.getInt(5),
                                    rs.getInt(6)
                            ));
                        }
                    }
                }
                psF.setLong(1, id);
                try (ResultSet rs = psF.executeQuery()) {
                    while (rs.next()) {
                        String rel = rs.getString(1);
                        boolean del = rs.getInt(2) == 1;
                        if (del) {
                            state.files.remove(rel);
                        } else {
                            state.files.put(rel, new FileRef(
                                    new ByteArrayKey(rs.getBytes(3)),
                                    rs.getLong(4),
                                    rs.getLong(5)
                            ));
                        }
                    }
                }
            }
        }
        return state;
    }

    private Long findBranchHead(String branch) throws SQLException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "SELECT head_snapshot FROM branches WHERE name = ?")) {
            ps.setString(1, branch);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getObject(1) != null) {
                    return rs.getLong(1);
                }
                return null;
            }
        }
    }

    private int distanceSinceLastCheckpoint(long snapshotId) throws SQLException {
        int dist = 0;
        Long cur = snapshotId;
        while (cur != null) {
            try (PreparedStatement ps = db.connection().prepareStatement(
                    "SELECT parent_id, is_checkpoint FROM snapshots WHERE id = ?")) {
                ps.setLong(1, cur);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) break;
                    if (rs.getInt(2) == 1) break;
                    dist++;
                    cur = rs.getObject(1) == null ? null : rs.getLong(1);
                }
            }
        }
        return dist;
    }

    // The cache describes the branch head. Update it atomically with that head;
    // avoid dirtying 8 KiB of header data for every unchanged region.
    private static void updateScanCache(Connection conn, String branch, Map<String, CachedEntry> previous,
                                        Map<String, CachedEntry> next, boolean incremental) throws SQLException {
        if (!incremental) {
            try (PreparedStatement clear = conn.prepareStatement("DELETE FROM scan_cache WHERE branch = ?")) {
                clear.setString(1, branch);
                clear.executeUpdate();
            }
        } else {
            try (PreparedStatement remove = conn.prepareStatement(
                    "DELETE FROM scan_cache WHERE branch = ? AND rel_path = ?")) {
                for (String path : previous.keySet()) {
                    if (next.containsKey(path)) continue;
                    remove.setString(1, branch);
                    remove.setString(2, path);
                    remove.addBatch();
                }
                remove.executeBatch();
            }
        }
        try (PreparedStatement upsert = conn.prepareStatement("""
                INSERT INTO scan_cache(branch, rel_path, mtime_millis, file_size, mca_header)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(branch, rel_path) DO UPDATE SET
                    mtime_millis=excluded.mtime_millis, file_size=excluded.file_size, mca_header=excluded.mca_header
                """)) {
            for (var entry : next.entrySet()) {
                CachedEntry old = previous.get(entry.getKey());
                CachedEntry value = entry.getValue();
                if (old == value || (old != null && old.mtimeMillis() == value.mtimeMillis()
                        && old.fileSize() == value.fileSize()
                        && java.util.Arrays.equals(old.mcaHeader(), value.mcaHeader()))) continue;
                upsert.setString(1, branch);
                upsert.setString(2, entry.getKey());
                upsert.setLong(3, value.mtimeMillis());
                upsert.setLong(4, value.fileSize());
                upsert.setBytes(5, value.mcaHeader());
                upsert.addBatch();
            }
            upsert.executeBatch();
        }
    }

    private Map<String, CachedEntry> loadScanCache(String branch) throws SQLException {
        Map<String, CachedEntry> map = new HashMap<>();
        try (PreparedStatement ps = db.connection().prepareStatement(
                "SELECT rel_path, mtime_millis, file_size, mca_header FROM scan_cache WHERE branch = ?")) {
            ps.setString(1, branch);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.put(rs.getString(1), new CachedEntry(rs.getLong(2), rs.getLong(3), rs.getBytes(4)));
                }
            }
        }
        return map;
    }

    private final class BackupSizes {
        // Switch to the sequential path before many random B-tree lookups overwhelm a HDD.
        private static final int MAX_PROBES = 128;
        private final Map<ByteArrayKey,Integer> touched = new HashMap<>();
        private final BlobSizeIndex cached;
        private Map<ByteArrayKey,Integer> index;
        private int probes;

        BackupSizes(boolean incremental) throws IOException {
            cached = (BlobSizeIndex) cachedView("sizes");
            if (!incremental && cached == null) index = loadAllBlobRawSizes();
        }

        private Integer lookup(ByteArrayKey hash) throws SQLException, IOException {
            var size = touched.get(hash);
            if (size != null) return size;
            if (cached != null) {
                int raw = cached.getOrDefault(hash.bytes(), 0, -1);
                return raw < 0 ? null : raw;
            }
            if (index == null && probes >= MAX_PROBES) index = loadAllBlobRawSizes();
            if (index != null) return index.get(hash);
            probes++;
            try (var q = db.connection().prepareStatement("SELECT raw_size FROM blobs WHERE hash=?")) {
                q.setBytes(1, hash.bytes());
                try (var rs = q.executeQuery()) {
                    if (!rs.next()) return null;
                    int bytes = rs.getInt(1);
                    touched.put(hash, bytes);
                    return bytes;
                }
            }
        }

        boolean isNew(ByteArrayKey hash, int bytes) throws SQLException, IOException {
            if (lookup(hash) != null) return false;
            touched.put(hash, bytes);
            return true;
        }

        int require(ByteArrayKey hash) throws SQLException, IOException {
            var bytes = lookup(hash);
            if (bytes == null) throw new IOException("Missing blob referenced by snapshot: " + hash);
            return bytes;
        }
    }

    private Map<ByteArrayKey, Integer> loadAllBlobRawSizes() throws IOException {
        Map<ByteArrayKey, Integer> sizes = new HashMap<>();
        try (Statement st = db.connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT hash, raw_size FROM blobs")) {
            while (rs.next()) {
                sizes.put(new ByteArrayKey(rs.getBytes(1)), rs.getInt(2));
            }
            return sizes;
        } catch (SQLException e) {
            throw new IOException("Failed to load blob raw sizes", e);
        }
    }

    private Map<Long, List<String>> loadTagsBySnapshot() throws SQLException {
        Map<Long, List<String>> out = new HashMap<>();
        try (Statement st = db.connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT snapshot_id, name FROM tags ORDER BY name ASC")) {
            while (rs.next()) {
                out.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getString(2));
            }
        }
        return out;
    }

    private static String computeContentHash(SnapshotState state) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            List<String> fileKeys = new ArrayList<>(state.files.keySet());
            Collections.sort(fileKeys);
            for (String k : fileKeys) {
                md.update((byte) 'F');
                md.update(k.getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(state.files.get(k).hash().bytes());
            }
            List<String> regionKeys = new ArrayList<>(state.chunks.keySet());
            Collections.sort(regionKeys);
            for (String rk : regionKeys) {
                Map<Integer, ChunkRef> slots = state.chunks.get(rk);
                byte[] regionName = rk.getBytes(StandardCharsets.UTF_8);
                List<Integer> slotList = new ArrayList<>(slots.keySet());
                Collections.sort(slotList);
                for (Integer slot : slotList) {
                    md.update((byte) 'C');
                    md.update(regionName);
                    md.update((byte) (slot >>> 8));
                    md.update((byte) (slot & 0xFF));
                    md.update(slots.get(slot).hash().bytes());
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    private static String computeHotspotSummary(List<Object[]> chunkDeltaRows, SnapshotState prevForCkpt) {
        if (chunkDeltaRows.isEmpty()) {
            return "no chunk changes";
        }
        Map<String, int[]> bounds = new LinkedHashMap<>(); // [count, minX, maxX, minZ, maxZ]
        for (Object[] row : chunkDeltaRows) {
            String regionPath = (String) row[0];
            if (!"region".equals(WorldLayoutScanner.extractRegionType(regionPath))) {
                continue;
            }
            int slot = (Integer) row[1];
            int del = (Integer) row[2];
            if (prevForCkpt != null && del == 0) {
                byte[] newHash = (byte[]) row[3];
                Map<Integer, ChunkRef> pm = prevForCkpt.chunks.get(regionPath);
                ChunkRef pr = pm == null ? null : pm.get(slot);
                if (pr != null && java.util.Arrays.equals(pr.hash().bytes(), newHash)) {
                    continue;
                }
            }
            AnvilRegionReader.RegionCoords rc = AnvilRegionReader.parseRegionCoords(Path.of(regionPath));
            int cx = rc.chunkX(slot);
            int cz = rc.chunkZ(slot);
            String dim = WorldLayoutScanner.extractDimensionLabel(regionPath);
            int[] b = bounds.computeIfAbsent(dim, k -> new int[]{0, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE});
            b[0]++;
            if (cx < b[1]) b[1] = cx;
            if (cx > b[2]) b[2] = cx;
            if (cz < b[3]) b[3] = cz;
            if (cz > b[4]) b[4] = cz;
        }
        if (bounds.isEmpty()) {
            return "metadata only";
        }
        String bestDim = null;
        int[] best = null;
        for (Map.Entry<String, int[]> e : bounds.entrySet()) {
            if (best == null || e.getValue()[0] > best[0]) {
                bestDim = e.getKey();
                best = e.getValue();
            }
        }
        return String.format("%s (%d..%d, %d..%d) ~%d chunks", bestDim, best[1], best[2], best[3], best[4], best[0]);
    }

    private static SnapshotInfo readSnapshotInfo(ResultSet rs, List<String> tags) throws SQLException {
        Long parentId = rs.getObject(3) == null ? null : rs.getLong(3);
        return new SnapshotInfo(
                rs.getLong(1),
                rs.getString(2),
                parentId,
                rs.getString(4),
                rs.getLong(5),
                rs.getString(6),
                rs.getString(7),
                rs.getInt(8) == 1,
                rs.getString(9),
                EnvironmentManifest.fromJson(rs.getString(10)),
                rs.getString(11),
                rs.getLong(12),
                rs.getLong(13),
                rs.getInt(14),
                rs.getString(15),
                tags
        );
    }

    private static long queryLong(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    @Override
    public synchronized void close() throws IOException {
        resetViews();
        try { policies.flush(); } finally { db.close(); }
    }
}
