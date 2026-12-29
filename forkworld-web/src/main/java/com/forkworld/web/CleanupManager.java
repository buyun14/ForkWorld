package com.forkworld.web;

import com.forkworld.core.anvil.RegionCleanup;
import com.forkworld.core.anvil.RegionCleanup.*;
import com.forkworld.core.engine.ForkWorldRepository;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/** One bounded preview and one pending stop operation per world. Never persist an executable command. */
public final class CleanupManager {
    private final ForkWorldRepository repo;
    private final RegionCleanup engine;
    private final boolean online;
    private record Ticket(String token, Plan plan, long expires, boolean release) {}
    private Ticket preview, queued;
    private volatile String phase = "";
    private boolean stopping;
    private final Path receipt;

    public CleanupManager(ForkWorldRepository repo, Path world, Path backups, boolean online) throws IOException {
        this.repo = repo;
        engine = new RegionCleanup(world, backups);
        this.online = online;
        if (!online) engine.recoverOffline();
        receipt = repo.dbPath().resolveSibling(repo.dbPath().getFileName()+".cleanup-result.txt");
        if (Files.isRegularFile(receipt) && Files.size(receipt)<8192) phase = Files.readString(receipt);
    }

    private void check(Selection s) throws IOException {
        repo.policies().checkHot(s.dim(),s.x1(),s.z1(),s.x2(),s.z2());
        for (int x=s.x1();x<=s.x2();x++) for (int z=s.z1();z<=s.z2();z++)
            if (repo.policies().built(s.dim(),x,z))
                throw new IllegalArgumentException("选区有玩家操作记录 (" + x + ", " + z + ")，请缩小范围");
    }

    public Map<String,Object> preview(Selection s) throws IOException { return preview(s,false); }

    public synchronized Map<String,Object> preview(Selection s, boolean release) throws IOException {
        if (queued != null || stopping) throw new IllegalArgumentException("已有清理计划或服务器正在停止");
        preview = null;
        check(s);
        Plan plan = engine.preview(s);
        if (plan.files().isEmpty()) throw new IllegalArgumentException("目标世界选区内没有可清理的数据");
        preview = new Ticket(UUID.randomUUID().toString(),plan,System.currentTimeMillis()+90000,release);
        return Map.ofEntries(Map.entry("token",preview.token), Map.entry("world",engine.root().toString()),
                Map.entry("backups",engine.backupRoot().toString()), Map.entry("external",engine.externalBackup()),
                Map.entry("online",online), Map.entry("terrain",plan.terrain()), Map.entry("entities",plan.entities()),
                Map.entry("poi",plan.poi()), Map.entry("removed",plan.removedFiles()), Map.entry("files",plan.files().size()),
                Map.entry("saved",plan.saved()), Map.entry("original",plan.originalBytes()), Map.entry("staged",plan.retainedBytes()));
    }

    synchronized Map<String,Object> status() {
        Map<String,Object> out = new HashMap<>();
        out.put("phase",phase);
        out.put("online",online);
        if (queued!=null) {
            out.put("selection",queued.plan.selection());
            out.put("id",queued.token);
            out.put("release",queued.release);
            out.put("expires",queued.expires);
        }
        return out;
    }

    synchronized void cancel(String id) {
        if (stopping || queued==null || !queued.token.equals(id)) throw new IllegalArgumentException("计划已变更");
        queued = null;
        phase = "清理计划已取消";
    }

    Map<String,String> confirm(String token, String phrase) throws IOException {
        Plan plan;
        boolean release;
        synchronized (this) {
            if (stopping || preview==null || preview.expires<System.currentTimeMillis() || !preview.token.equals(token))
                throw new IllegalArgumentException("清理预览已失效");
            plan = preview.plan;
            release = preview.release;
            preview = null;
            if (!(release ? "永久清理" : "清理").equals(phrase))
                throw new IllegalArgumentException("清理确认文字不匹配");
            check(plan.selection());
            if (online) {
                queued = new Ticket(UUID.randomUUID().toString(),plan,System.currentTimeMillis()+86400000L,release);
                phase = "已预约本次进程正常停服时清理";
                return Map.of("message",phase);
            }
        }
        synchronized (repo) {
            return Map.of("message",run(plan,this::check,ignored -> {},release));
        }
    }

    /** The panel is closed and no further Atlas edits can be accepted after this check. */
    public synchronized void freeze(RegionCleanup.Guard additionalGuard) throws IOException {
        stopping = true;
        if (queued == null) return;
        try {
            additionalGuard.check(queued.plan.selection());
            check(queued.plan.selection());
            if (queued.expires<System.currentTimeMillis()) throw new IOException("清理计划已过期");
        } catch (IOException | RuntimeException e) {
            queued = null;
            record("取消清理 · " + e.getMessage());
            throw e;
        }
    }

    public synchronized void afterStop(Consumer<String> log) throws IOException {
        if (!stopping || queued == null) return;
        boolean release = queued.release;
        Plan plan = queued.plan;
        queued = null;
        log.accept(run(plan, ignored -> {},log,release));
    }

    private String run(Plan plan, RegionCleanup.Guard guard, Consumer<String> log, boolean release) throws IOException {
        Result result;
        try {
            result = engine.apply(online ? engine.afterClose(plan) : plan,guard,step -> {
                phase = step;
                log.accept(step);
            },release);
        } catch (IOException | RuntimeException e) {
            record("清理未完成 · " + e.getMessage());
            throw e;
        }
        record("世界文件减少 " + result.saved() + " B · " +
                (result.backup().isEmpty() ? "临时原档已释放" : "原档 " + result.backup()));
        return phase;
    }

    private void record(String value) throws IOException {
        phase = value;
        Files.writeString(receipt,value,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,LinkOption.NOFOLLOW_LINKS);
    }
}
