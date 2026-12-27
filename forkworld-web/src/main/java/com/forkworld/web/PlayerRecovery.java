package com.forkworld.web;

import com.forkworld.core.engine.SnapshotInspector;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.storage.SqliteBlobStore;
import com.google.gson.Gson;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

import static java.nio.file.StandardOpenOption.*;

/** A single guarded player operation per repository. No directory walks or world-wide backup. */
public final class PlayerRecovery {
    private static final Gson JSON = new Gson();
    private final Path world, folder, pending;
    private final SnapshotInspector reader;
    private final EnvironmentManifest live;
    private final Confirmations<Plan> tokens = new Confirmations<>();

    public PlayerRecovery(Path db, Path world, EnvironmentManifest live) throws IOException {
        this.world = world.toRealPath();
        if (!Files.isRegularFile(this.world.resolve("level.dat"))) throw new IOException("世界缺少 level.dat");
        this.folder = db.toRealPath().resolveSibling(db.getFileName() + ".player-recovery");
        if (folder.normalize().startsWith(this.world)) throw new IOException("玩家保护目录必须位于世界之外");
        this.pending = folder.resolve("pending.json");
        this.reader = new SnapshotInspector(db);
        this.live = live;
    }

    record Request(long ref, String uuid, PlayerPatch.Selection selection) {}
    private record Plan(Request request, String original, String result, String path) {}
    private record Job(UUID id, String uuid, long ref, String path, String original, String result,
                       EnvironmentManifest environment, long expires) {}
    private record Prepared(Plan plan, PlayerPatch.Result patch, byte[] original) {}
    private static String hash(byte[] data) { return SqliteBlobStore.sha256(data).toHex(); }

    private Path target(String uuid) throws IOException {
        if (uuid == null || !UUID.fromString(uuid).toString().equals(uuid))
            throw new IllegalArgumentException("无效 UUID");
        var modern = world.resolve("players/data/" + uuid + ".dat");
        var legacy = world.resolve("playerdata/" + uuid + ".dat");
        Path path = Files.exists(modern) ? modern : legacy;
        if (!Files.isRegularFile(path) || !path.toRealPath().equals(path))
            throw new IOException("找不到玩家原档或路径含符号链接");
        return path;
    }

    private static byte[] read(Path path) throws IOException {
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes((8 << 20) + 1);
            if (bytes.length > 8 << 20) throw new IOException("文件超过 8 MiB");
            return bytes;
        }
    }

    private Prepared prepare(Request request) throws IOException {
        if (request == null || request.selection == null) throw new IllegalArgumentException("缺少恢复项");
        if (Files.exists(pending)) throw new IllegalArgumentException("已有待应用的玩家恢复，请先取消或重启");
        var path = target(request.uuid);
        if (live != null && (live.mods().isEmpty() || !live.equals(reader.environment(request.ref))))
            throw new IllegalArgumentException("来源与当前模组环境不一致，请先在离线副本验证");
        var original = read(path);
        var patch = PlayerPatch.merge(original, reader.playerData(request.ref, request.uuid), request.selection);
        var plan = new Plan(request, hash(original), hash(patch.data()), path.toString());
        return new Prepared(plan, patch, original);
    }

    Map<String,Object> preview(Request request) throws IOException {
        var prepared = prepare(request);
        String token = tokens.issue("player", System.currentTimeMillis() + 90000, prepared.plan);
        return Map.of("token", token, "changes", prepared.patch.changes(), "scheduled", live != null,
                "world", world.toString(), "original", prepared.plan.original);
    }

    private static void save(Path path, byte[] data) throws IOException {
        try (var channel = FileChannel.open(path, CREATE_NEW, WRITE)) {
            var buffer = java.nio.ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }

    private Path backup(Job job) { return folder.resolve(job.id + ".original.dat"); }
    private Path replacement(Job job) { return folder.resolve(job.id + ".merged.dat"); }

    Map<String,Object> confirm(String token) throws IOException {
        var plan = tokens.consume(token, "player");
        if (live != null) return commit(plan);
        try (var file = FileChannel.open(world.resolve("session.lock"), CREATE, WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = file.tryLock()) {
            if (lock == null) throw new IOException("世界正在被使用，请先停服");
            return commit(plan);
        } catch (java.nio.channels.OverlappingFileLockException e) {
            throw new IOException("世界正在被使用，请先停服", e);
        }
    }

    private Map<String,Object> commit(Plan plan) throws IOException {
        var prepared = prepare(plan.request);
        if (!prepared.plan.equals(plan)) throw new IllegalArgumentException("预览后存档发生变化，请重新预览");
        var job = new Job(UUID.randomUUID(), plan.request.uuid, plan.request.ref, plan.path, plan.original,
                plan.result, live, System.currentTimeMillis() + 86400000L);
        Files.createDirectories(folder);
        if (!folder.toRealPath().equals(folder.normalize())) throw new IOException("保护目录含符号链接");
        save(backup(job), prepared.original);
        save(replacement(job), prepared.patch.data());
        save(folder.resolve(job.id + ".json"), JSON.toJson(job).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (live == null) apply(job);
        else {
            // Publish only a fully written manifest. Never replace another queued operation.
            Files.createLink(pending, folder.resolve(job.id + ".json"));
        }
        return Map.of("scheduled", live != null, "backup", backup(job).toString(), "id", job.id);
    }

    private void apply(Job job) throws IOException {
        Path dest = target(job.uuid);
        if (!dest.toString().equals(job.path) || !Objects.equals(job.environment, live)
                || job.expires < System.currentTimeMillis()) throw new IOException("恢复环境已变更或计划过期");
        byte[] bytes = read(replacement(job));
        if (!hash(bytes).equals(job.result) || !hash(read(backup(job))).equals(job.original))
            throw new IOException("保护备份或待恢复文件校验失败");
        Path tmp = Files.createTempFile(dest.getParent(), "forkworld-", ".tmp");
        try {
            try (var out = FileChannel.open(tmp, WRITE)) {
                var data = java.nio.ByteBuffer.wrap(bytes);
                while (data.hasRemaining()) out.write(data);
                out.force(true);
            }
            if (!hash(read(tmp)).equals(job.result)) throw new IOException("写入校验失败");
            if (!hash(read(dest)).equals(job.original)) throw new IOException("玩家存档已变化，停止恢复");
            Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private Job pendingJob() throws IOException {
        return JSON.fromJson(Files.readString(pending), Job.class);
    }

    Map<String,Object> status() throws IOException {
        var status = new HashMap<String,Object>();
        status.put("mode", live == null ? "offline" : "startup");
        if (live != null && Files.exists(pending)) {
            var job = pendingJob();
            status.put("pending", Map.of("uuid", job.uuid, "ref", job.ref, "id", job.id, "expires", job.expires));
        }
        Path last = folder.resolve("last.txt");
        if (Files.isRegularFile(last)) status.put("last", Files.readString(last));
        return status;
    }

    void cancel(String id) throws IOException {
        if (live == null) throw new IllegalArgumentException("离线面板不能取消启动计划");
        Job job = pendingJob();
        if (!job.id.toString().equals(id)) throw new IllegalArgumentException("计划已变更");
        Files.move(pending, folder.resolve(job.id + ".cancelled.json"));
    }

    /** Called once while Minecraft holds the world lock, before accepting logins. */
    public void onStarting() throws IOException {
        if (live == null || !Files.exists(pending)) return;
        if (!folder.toRealPath().equals(folder) || Files.isSymbolicLink(pending))
            throw new IOException("保护目录或计划含符号链接");
        Job job = pendingJob();
        Files.move(pending, folder.resolve(job.id + ".claimed.json"));
        String label = job.uuid + " · #" + job.ref + " · " + job.id;
        try {
            apply(job);
        } catch (IOException | RuntimeException e) {
            Files.writeString(folder.resolve("last.txt"), "未应用 " + label + " · " + e.getMessage());
            throw e;
        }
        Files.writeString(folder.resolve("last.txt"), "已恢复 " + label);
    }
}
