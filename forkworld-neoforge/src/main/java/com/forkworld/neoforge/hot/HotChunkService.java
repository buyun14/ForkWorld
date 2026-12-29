package com.forkworld.neoforge.hot;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.model.PendingOp;
import com.forkworld.core.model.SnapshotInfo;
import com.forkworld.neoforge.backup.DirtyRegionTracker;
import com.forkworld.neoforge.config.ForkWorldConfig;
import com.forkworld.web.WebServerBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import com.forkworld.web.Confirmations;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Live hot chunk restore & reset engine compatible with MC 26.3 and C2ME.
 * - Unloaded chunks are written/cleared directly through ChunkMap.write(...) (same IOWorker/C2ME path).
 * - Loaded chunks evacuate players to safe spawn, hot-swap sections & block entities in-place
 *   using SerializableChunkData.parse(...), recalculate heightmaps, mark unsaved, and broadcast
 *   ClientboundLevelChunkWithLightPacket to tracking clients.
 */
public final class HotChunkService {
    private static final Logger LOGGER = LoggerFactory.getLogger("ForkWorld-HotOps");
    private static final long CONFIRM_TTL_MS = 60_000L;

    private record PendingConfirm(
            String opType, // "restore" or "reset"
            String ref,
            String dimension,
            int x1, int z1, int x2, int z2,
            int available, List<int[]> missing
    ) {
    }

    private final Confirmations<PendingConfirm> pendingConfirms = new Confirmations<>();
    private final Supplier<ForkWorldRepository> repoSupplier;
    private final PreOpBackupHook preOpBackupHook;

    @FunctionalInterface
    public interface PreOpBackupHook {
        void runBlockingBackup(MinecraftServer server, String reason, String message) throws Exception;
    }

    public HotChunkService(Supplier<ForkWorldRepository> repoSupplier, PreOpBackupHook preOpBackupHook) {
        this.repoSupplier = repoSupplier;
        this.preOpBackupHook = preOpBackupHook;
    }

    public WebServerBridge.HotOpPreview previewRestore(
            MinecraftServer server, String ref, String dimension, int rx1, int rz1, int rx2, int rz2) throws IOException {
        return buildPreview(server, "restore", ref, dimension, rx1, rz1, rx2, rz2);
    }

    public WebServerBridge.HotOpPreview previewReset(
            MinecraftServer server, String dimension, int rx1, int rz1, int rx2, int rz2) throws IOException {
        return buildPreview(server, "reset", null, dimension, rx1, rz1, rx2, rz2);
    }

    public WebServerBridge.HotOpPreview previewRegenerate(MinecraftServer server, String dimension,
            int x1,int z1,int x2,int z2) throws IOException {
        return buildPreview(server,"regenerate",null,dimension,x1,z1,x2,z2);
    }

    private WebServerBridge.HotOpPreview buildPreview(
            MinecraftServer server, String opType, String ref, String dimension,
            int rx1, int rz1, int rx2, int rz2) throws IOException {
        int x1 = Math.min(rx1, rx2), x2 = Math.max(rx1, rx2);
        int z1 = Math.min(rz1, rz2), z2 = Math.max(rz1, rz2);
        if (x1 < -1875000 || z1 < -1875000 || x2 >= 1875000 || z2 >= 1875000)
            throw new IllegalArgumentException("Outside world bounds");
        long area = (x2 - x1 + 1L) * (z2 - z1 + 1L);
        int total = (int)Math.min(area, Integer.MAX_VALUE);
        boolean now = "regenerate".equals(opType);
        int maxAllowed = ForkWorldConfig.MAX_HOT_CHUNKS_PER_OP.get();
        if (now) maxAllowed = Math.min(maxAllowed,ForkWorldConfig.MAX_REGENERATE.get());
        if (area > maxAllowed) {
            throw new IllegalArgumentException("Selection of " + total + " chunks exceeds maxHotChunksPerOp=" + maxAllowed);
        }

        ForkWorldRepository repo = requireRepo();
        repo.policies().checkHot(dimension,x1,z1,x2,z2);
        String resolvedRef = null;
        if ("restore".equals(opType)) {
            SnapshotInfo snap = repo.resolveSnapshotInfo(ref);
            resolvedRef = String.valueOf(snap.id());
        }

        ServerLevel level = resolveLevel(server, dimension);
        CompletableFuture<int[]> countsFuture = new CompletableFuture<>();
        CompletableFuture<List<String>> playersFuture = new CompletableFuture<>();

        server.execute(() -> {
            try {
                int loaded = 0, unloaded = 0, forced = 0;
                ServerChunkCache cache = level.getChunkSource();
                for (int cx = x1; cx <= x2; cx++) {
                    for (int cz = z1; cz <= z2; cz++) {
                        if (cache.getChunkNow(cx, cz) != null ||
                                (now && cache.chunkMap.getUpdatingChunkIfPresent(ChunkPos.pack(cx,cz)) != null)) loaded++;
                        else unloaded++;
                        // Note: forced chunk check if available on ServerLevel
                    }
                }
                List<String> players = findAffectedPlayers(level, x1, z1, x2, z2)
                        .stream().map(p -> p.getName().getString()).toList();
                countsFuture.complete(new int[]{loaded, unloaded, forced});
                playersFuture.complete(players);
            } catch (Throwable t) {
                countsFuture.completeExceptionally(t);
            }
        });

        int[] counts;
        List<String> affected;
        try {
            counts = countsFuture.get(15, TimeUnit.SECONDS);
            affected = playersFuture.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IOException("Timed out inspecting loaded chunk state: " + e.getMessage(), e);
        }

        if (now && (counts[0] != 0 || !affected.isEmpty()))
            throw new IllegalArgumentException("立即生成只支持未加载且无人靠近的选区");
        List<int[]> missing = resolvedRef == null ? List.of() :
                repo.missingTerrain(resolvedRef, dimension, x1, z1, x2, z2);
        int available = total - missing.size();
        long expires = System.currentTimeMillis() + CONFIRM_TTL_MS;
        String token = available == 0 ? "" : pendingConfirms.issue(opType, expires,
                new PendingConfirm(opType, resolvedRef, dimension, x1, z1, x2, z2, available, missing));

        boolean autoBackup = now || ForkWorldConfig.HOT_OP_AUTO_BACKUP.get();
        String msg = "restore".equals(opType)
                ? "Will hot-restore " + available + " chunk(s) in " + dimension + " from snapshot #" + resolvedRef + " (valid 60s)."
                : (now ? "Regenerate now: " : "Delete terrain, generate on next load: ") + total + " chunk(s) in " + dimension + " (valid 60s).";
        return new WebServerBridge.HotOpPreview(token, opType, dimension, x1, z1, x2, z2,
                total, counts[0], counts[1], counts[2], affected, autoBackup, resolvedRef, expires, missing, msg);
    }

    public WebServerBridge.HotOpResult executeByToken(MinecraftServer server, String confirmToken) throws Exception {
        return executeByToken(server, confirmToken, null);
    }

    public WebServerBridge.HotOpResult executeByToken(MinecraftServer server, String confirmToken,
                                                       String expected) throws Exception {
        PendingConfirm pc = pendingConfirms.consume(confirmToken, expected);
        requireRepo().policies().checkHot(pc.dimension,pc.x1,pc.z1,pc.x2,pc.z2);
        if ("restore".equals(pc.opType)) {
            return executeRestore(server, pc);
        } else {
            return executeReset(server, pc);
        }
    }

    private WebServerBridge.HotOpResult executeRestore(MinecraftServer server, PendingConfirm pc) throws Exception {
        ForkWorldRepository repo = requireRepo();
        ServerLevel level = resolveLevel(server, pc.dimension);

        // 1. Optional safety snapshot (configurable via hotOpAutoBackup)
        if (ForkWorldConfig.HOT_OP_AUTO_BACKUP.get()) {
            preOpBackupHook.runBlockingBackup(server, "pre-hot-restore",
                    "before hot restore " + pc.dimension + " (" + pc.x1 + "," + pc.z1 + ")..(" + pc.x2 + "," + pc.z2 + ")");
        }

        // 2. Load raw chunk NBT payloads off-thread from SQLite CAS
        List<ChunkToRestore> payloads = new ArrayList<>();
        repo.loadTerrainSelection(pc.ref, pc.dimension, pc.x1, pc.z1, pc.x2, pc.z2, pc.missing,
                (x,z,raw) -> payloads.add(new ChunkToRestore(x,z,readCompoundTag(raw))));

        if (payloads.size() != pc.available || payloads.isEmpty())
            throw new IllegalStateException("Source coverage changed. Preview again.");
        repo.policies().checkHot(pc.dimension,pc.x1,pc.z1,pc.x2,pc.z2);
        // 3. Evacuate affected players on main thread
        List<String> evacuated = evacuateOnMainThread(server, level, pc.x1, pc.z1, pc.x2, pc.z2,
                "ForkWorld 正在热回滚目标区块，已将您暂时传送至出生点。");

        // 4. Apply restore on main thread (hot-swap loaded chunks; ChunkMap.write unloaded chunks)
        CompletableFuture<int[]> resultFuture = new CompletableFuture<>();
        server.execute(() -> {
            try {
                int applied = 0;
                int hotSwapped = 0;
                ServerChunkCache cache = level.getChunkSource();
                Set<Heightmap.Types> heightTypes = EnumSet.of(
                        Heightmap.Types.MOTION_BLOCKING,
                        Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                        Heightmap.Types.OCEAN_FLOOR,
                        Heightmap.Types.WORLD_SURFACE
                );

                for (ChunkToRestore item : payloads) {
                    ChunkPos pos = new ChunkPos(item.cx, item.cz);
                    LevelChunk live = cache.getChunkNow(item.cx, item.cz);
                    if (live == null) {
                        cache.chunkMap.write(pos, item.tag);
                        applied++;
                    } else {
                        hotSwapLoadedChunk(level, live, item.tag, heightTypes);
                        live.markUnsaved();
                        ClientboundLevelChunkWithLightPacket pkt = new ClientboundLevelChunkWithLightPacket(
                                live, cache.getLightEngine(), null, null);
                        for (ServerPlayer p : cache.chunkMap.getPlayers(pos, false)) {
                            p.connection.send(pkt);
                        }
                        applied++;
                        hotSwapped++;
                    }
                }
                int[] result = {applied, hotSwapped};
                cache.chunkMap.synchronize(true).whenComplete((ignored, error) -> {
                    if (error == null) resultFuture.complete(result);
                    else resultFuture.completeExceptionally(error);
                });
            } catch (Throwable t) {
                resultFuture.completeExceptionally(t);
            }
        });

        int[] res = resultFuture.get();
        String msg = String.format("Hot restored %d chunk(s) (%d loaded hot-swapped) from #%s in %s.",
                res[0], res[1], pc.ref, pc.dimension);
        LOGGER.info("[ForkWorld] {}", msg);
        return new WebServerBridge.HotOpResult(true, res[0], res[1], 0, evacuated, msg);
    }

    private void hotSwapLoadedChunk(ServerLevel level, LevelChunk target, CompoundTag tag,
                                    Set<Heightmap.Types> heightTypes) {
        SerializableChunkData parsed = SerializableChunkData.parse(level, level.palettedContainerFactory(), tag);
        if (parsed == null) {
            throw new IllegalStateException("Failed to parse snapshot chunk NBT at " + target.getPos());
        }
        LevelChunkSection[] targetSections = target.getSections();
        int minSecY = target.getMinSectionY();

        // Replace every section with fresh empty section first, then fill from snapshot
        for (int i = 0; i < targetSections.length; i++) {
            targetSections[i] = new LevelChunkSection(level.palettedContainerFactory());
        }
        for (SerializableChunkData.SectionData sd : parsed.sectionData()) {
            int idx = sd.y() - minSecY;
            if (idx >= 0 && idx < targetSections.length && sd.chunkSection() != null) {
                targetSections[idx] = sd.chunkSection();
            }
        }

        // Clear and restore block entities from snapshot NBT
        target.clearAllBlockEntities();
        for (CompoundTag beTag : parsed.blockEntities()) {
            BlockPos bePos = BlockEntity.getPosFromTag(target.getPos(), beTag);
            BlockState state = target.getBlockState(bePos);
            BlockEntity be = BlockEntity.loadStatic(bePos, state, beTag, level.registryAccess());
            if (be != null) {
                target.setBlockEntity(be);
            }
        }

        Heightmap.primeHeightmaps(target, heightTypes);
    }

    // Never block the tick thread waiting for generation. Clear the entire bounded group first:
    // generating one chunk may load its neighbours, so deleting in a per-chunk loop would race.
    private WebServerBridge.HotOpResult regenerate(MinecraftServer server, ServerLevel level, PendingConfirm pc)
            throws Exception {
        var cache = level.getChunkSource();
        var positions = new ArrayList<ChunkPos>();
        for (int x=pc.x1;x<=pc.x2;x++) for (int z=pc.z1;z<=pc.z2;z++) positions.add(new ChunkPos(x,z));
        var cleared = new CompletableFuture<Void>();
        server.execute(() -> {
            try {
                for (var pos : positions) {
                    if (cache.chunkMap.getUpdatingChunkIfPresent(pos.pack()) != null || cache.hasChunk(pos.x(),pos.z()))
                        throw new IllegalStateException("选区已加载，已中止");
                }
                if (!findAffectedPlayers(level,pc.x1,pc.z1,pc.x2,pc.z2).isEmpty())
                    throw new IllegalStateException("有玩家进入选区");
                var writes = positions.stream().map(p -> cache.chunkMap.write(p,(CompoundTag)null)).toArray(CompletableFuture[]::new);
                var flush = cache.chunkMap.synchronize(true);
                CompletableFuture.allOf(CompletableFuture.allOf(writes),flush).whenComplete((v,e) -> {
                    if (e!=null) cleared.completeExceptionally(e);
                    else cleared.complete(null);
                });
            } catch (Throwable e) { cleared.completeExceptionally(e); }
        });
        cleared.get();
        for (var pos : positions) {
            var generated = new CompletableFuture<Void>();
            server.execute(() -> {
                try {
                    cache.getChunkFuture(pos.x(),pos.z(),net.minecraft.world.level.chunk.status.ChunkStatus.FULL,true)
                            .whenComplete((result,e) -> {
                                if (e != null) generated.completeExceptionally(e);
                                else if (!result.isSuccess()) generated.completeExceptionally(new IOException(result.getError()));
                                else generated.complete(null);
                            });
                } catch (Throwable e) { generated.completeExceptionally(e); }
            });
            generated.get(120,TimeUnit.SECONDS);
        }
        return new WebServerBridge.HotOpResult(true,positions.size(),0,0,List.of(),
                "已请求并加载 " + positions.size() + " 个完整地形区块，随游戏正常保存");
    }

    private WebServerBridge.HotOpResult executeReset(MinecraftServer server, PendingConfirm pc) throws Exception {
        ForkWorldRepository repo = requireRepo();
        ServerLevel level = resolveLevel(server, pc.dimension);

        boolean now = "regenerate".equals(pc.opType);
        if (now || ForkWorldConfig.HOT_OP_AUTO_BACKUP.get()) {
            preOpBackupHook.runBlockingBackup(server, "pre-hot-reset",
                    "before hot reset " + pc.dimension + " (" + pc.x1 + "," + pc.z1 + ")..(" + pc.x2 + "," + pc.z2 + ")");
        }

        // 2. Evacuate affected players
        requireRepo().policies().checkHot(pc.dimension,pc.x1,pc.z1,pc.x2,pc.z2);
        if (now) return regenerate(server,level,pc);
        List<String> evacuated = evacuateOnMainThread(server, level, pc.x1, pc.z1, pc.x2, pc.z2,
                "ForkWorld 正在重置目标区块，已将您暂时传送至出生点。");

        // 3. Clear unloaded chunks directly via ChunkMap.write(pos, null); defer loaded chunks to pending_ops
        CompletableFuture<int[]> resultFuture = new CompletableFuture<>();
        server.execute(() -> {
            try {
                int cleared = 0;
                int deferred = 0;
                ServerChunkCache cache = level.getChunkSource();
                for (int cx = pc.x1; cx <= pc.x2; cx++) {
                    for (int cz = pc.z1; cz <= pc.z2; cz++) {
                        ChunkPos pos = new ChunkPos(cx, cz);
                        if (cache.getChunkNow(cx, cz) == null) {
                            cache.chunkMap.write(pos, (CompoundTag) null);
                            cleared++;
                        } else {
                            repo.addPendingOp("RESET", pc.dimension, cx, cz, null);
                            deferred++;
                        }
                    }
                }
                int[] result = {cleared, deferred};
                if (cleared == 0) resultFuture.complete(result);
                else cache.chunkMap.synchronize(true).whenComplete((ignored, error) -> {
                    if (error == null) resultFuture.complete(result);
                    else resultFuture.completeExceptionally(error);
                });
            } catch (Throwable t) {
                resultFuture.completeExceptionally(t);
            }
        });

        int[] res = resultFuture.get();
        String msg = res[1] == 0
                ? String.format("Reset %d unloaded chunk(s) in %s; fresh terrain will regenerate on next visit.", res[0], pc.dimension)
                : String.format("Reset %d unloaded chunk(s); queued %d currently loaded chunk(s) to clear on next server stop.", res[0], res[1]);
        LOGGER.info("[ForkWorld] {}", msg);
        return new WebServerBridge.HotOpResult(true, res[0], 0, res[1], evacuated, msg);
    }

    /**
     * Executes any deferred chunk RESET ops queued in SQLite after worlds are stopped/unloaded.
     * Safe to invoke during ServerStoppingEvent right after save flush finishes, or on startup.
     */
    public void flushPendingOpsOnShutdown(MinecraftServer server) {
        ForkWorldRepository repo = repoSupplier.get();
        if (repo == null) return;
        try {
            List<PendingOp> ops = repo.listPendingOps();
            if (ops.isEmpty()) return;
            int done = 0;
            for (PendingOp op : ops) {
                if ("RESET".equals(op.opType())) {
                    try {
                        repo.policies().checkHot(op.dimension(),op.chunkX(),op.chunkZ(),op.chunkX(),op.chunkZ());
                        ServerLevel level = resolveLevel(server, op.dimension());
                        level.getChunkSource().chunkMap.write(new ChunkPos(op.chunkX(), op.chunkZ()), (CompoundTag) null);
                        repo.markPendingOpDone(op.id(), "DONE");
                        done++;
                    } catch (Exception e) {
                        LOGGER.warn("[ForkWorld] Pending op #{} failed: {}", op.id(), e.getMessage());
                    }
                }
            }
            if (done > 0) {
                for (ServerLevel lvl : server.getAllLevels()) {
                    lvl.getChunkSource().chunkMap.synchronize(true);
                }
                LOGGER.info("[ForkWorld] Executed {} deferred chunk reset op(s) on shutdown.", done);
            }
        } catch (IOException e) {
            LOGGER.warn("[ForkWorld] Failed reading pending ops queue: {}", e.getMessage());
        }
    }

    private List<String> evacuateOnMainThread(MinecraftServer server, ServerLevel level,
                                              int x1, int z1, int x2, int z2, String reason) throws Exception {
        CompletableFuture<List<String>> fut = new CompletableFuture<>();
        server.execute(() -> {
            try {
                List<ServerPlayer> players = findAffectedPlayers(level, x1, z1, x2, z2);
                List<String> names = new ArrayList<>();
                ServerLevel overworld = server.overworld();
                LevelData.RespawnData spawnData = overworld.getRespawnData();
                BlockPos sp = spawnData.pos();
                for (ServerPlayer p : players) {
                    p.teleportTo(overworld, sp.getX() + 0.5, sp.getY() + 1.0, sp.getZ() + 0.5,
                            Set.of(), p.getYRot(), p.getXRot(), false);
                    p.sendSystemMessage(Component.literal("[ForkWorld] " + reason));
                    names.add(p.getName().getString());
                }
                fut.complete(names);
            } catch (Throwable t) {
                fut.completeExceptionally(t);
            }
        });
        return fut.get(15, TimeUnit.SECONDS);
    }

    private List<ServerPlayer> findAffectedPlayers(ServerLevel level, int x1, int z1, int x2, int z2) {
        int buf = ForkWorldConfig.EVACUATE_BUFFER_CHUNKS.get();
        int minCx = x1 - buf, maxCx = x2 + buf;
        int minCz = z1 - buf, maxCz = z2 + buf;
        List<ServerPlayer> out = new ArrayList<>();
        for (ServerPlayer p : level.players()) {
            ChunkPos cp = p.chunkPosition();
            if (cp.x() >= minCx && cp.x() <= maxCx && cp.z() >= minCz && cp.z() <= maxCz) {
                out.add(p);
            }
        }
        return out;
    }

    private ServerLevel resolveLevel(MinecraftServer server, String dimStr) {
        Identifier id = Identifier.parse(dimStr);
        ResourceKey<Level> key = ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION, id);
        ServerLevel level = server.getLevel(key);
        if (level == null) {
            throw new IllegalArgumentException("Unknown or unloaded dimension: " + dimStr);
        }
        return level;
    }

    private ForkWorldRepository requireRepo() {
        ForkWorldRepository repo = repoSupplier.get();
        if (repo == null) {
            throw new IllegalStateException("ForkWorld repository is not initialized");
        }
        return repo;
    }

    private static CompoundTag readCompoundTag(byte[] raw) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            return NbtIo.read(in);
        }
    }

    private record ChunkToRestore(int cx, int cz, CompoundTag tag) {
    }
}
