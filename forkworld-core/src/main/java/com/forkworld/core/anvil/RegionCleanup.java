package com.forkworld.core.anvil;

import com.forkworld.core.storage.SqliteBlobStore;
import com.google.gson.Gson;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static java.nio.file.StandardCopyOption.*;
import static java.nio.file.StandardOpenOption.*;

/** Offline Anvil surgery. Never opens an MCA for in-place writing or inflates chunk NBT. */
public final class RegionCleanup {
    public record Selection(String dim, int x1, int z1, int x2, int z2, boolean entities, boolean poi, int delayMs) {
        public Selection {
            if (dim == null || !dim.matches("[a-z0-9_-][a-z0-9_.-]*:[a-z0-9_-][a-z0-9_.-]*(/[a-z0-9_-][a-z0-9_.-]*)*")
                    || dim.length() > 200 || x1 > x2 || z1 > z2 || x1 < -1875000 || z1 < -1875000
                    || x2 >= 1875000 || z2 >= 1875000 || delayMs < 0 || delayMs > 1000)
                throw new IllegalArgumentException("维度、选区或限速参数无效");
            if ((1L + (x2 >> 5) - (x1 >> 5)) * (1L + (z2 >> 5) - (z1 >> 5)) > 64)
                throw new IllegalArgumentException("单次最多覆盖 64 个区域，请分批操作");
        }
        boolean includes(int x, int z) { return x >= x1 && x <= x2 && z >= z1 && z <= z2; }
    }
    public record Entry(String relative, long size, long modified, String header, long compacted, String tail) {}
    public record Plan(Selection selection, List<Entry> files, int terrain, int entities, int poi,
                       long originalBytes, long retainedBytes, int removedFiles) {
        public long saved() { return originalBytes - retainedBytes; }
    }
    public record Result(String backup, long saved, int files) {}
    private record Sector(int index, int offset, int count) {}
    private record Journal(String world, String backup, List<String> paths) {}
    private static final Gson JSON = new Gson();
    private static final Pattern EXTERNAL = Pattern.compile("c\\.(-?\\d+)\\.(-?\\d+)\\.mcc");
    private final Path world, backups;
    private final boolean separate;

    public RegionCleanup(Path world, Path backups) throws IOException {
        this.world = world.toRealPath();
        if (!Files.isRegularFile(this.world.resolve("level.dat"))) throw new IOException("缺少 level.dat");
        Path requested = backups.toAbsolutePath().normalize();
        Path parent = requested;
        while (parent != null && Files.notExists(parent)) parent = parent.getParent();
        if (parent == null || !Files.isDirectory(parent)) throw new IOException("无法访问备份磁盘");
        // Resolve the existing prefix before appending missing directories (Windows 8.3 aliases included).
        this.backups = parent.toRealPath().resolve(parent.relativize(requested));
        if (this.backups.startsWith(this.world)) throw new IOException("备份目录必须在世界之外");
        separate = !Files.getFileStore(parent).equals(Files.getFileStore(this.world));
    }

    public boolean externalBackup() { return separate; }
    public Path backupRoot() { return backups; }
    public Path root() { return world; }

    private Path dimension(String id) throws IOException {
        Path modern = world.resolve("dimensions").resolve(id.replace(':','/'));
        Path legacy = switch (id) {
            case "minecraft:overworld" -> world;
            case "minecraft:the_nether" -> world.resolve("DIM-1");
            case "minecraft:the_end" -> world.resolve("DIM1");
            default -> null;
        };
        if (legacy != null && Files.isDirectory(legacy.resolve("region"))) {
            if (Files.exists(modern.resolve("region"))) throw new IOException("同时存在两种维度布局，无法判断目标");
            return legacy;
        }
        return modern;
    }

    private static void safe(Path file) throws IOException {
        if (!file.toRealPath().equals(file)) throw new IOException("拒绝符号链接 " + file);
    }

    private static boolean stub(Path file, int offset) throws IOException {
        try (var ch = FileChannel.open(file,READ)) {
            var data = ByteBuffer.allocate(5);
            ch.position(4096L * offset);
            while (data.hasRemaining()) if (ch.read(data)<0) throw new EOFException();
            return data.getInt(0)==1 && (data.get(4)&128)!=0;
        }
    }

    private static List<Sector> sectors(Path file, byte[] header, long size) throws IOException {
        if (size < 8192) throw new IOException("区域文件长度异常");
        var list = new ArrayList<Sector>();
        for (int i = 0; i < 1024; i++) {
            int loc = AnvilRegionReader.getLocation(header, i);
            if (loc == 0) continue;
            if ((loc & 255) == 0 || (loc >>> 8) + (loc & 255) > (size+4095) / 4096)
                throw new IOException("区域扇区越界");
            list.add(new Sector(i, loc >>> 8, loc & 255));
        }
        list.sort(Comparator.comparingInt(Sector::offset));
        int end = 2;
        for (var s : list) {
            if (s.offset < end) throw new IOException("区域扇区重叠");
            end = s.offset + s.count;
        }
        // Minecraft may defer sector padding until RegionFile.close(). Require a complete
        // final record, never accept a cut payload or an unexplained partial sector.
        if (size % 4096 != 0) {
            if (list.isEmpty() || end != (size + 4095) / 4096) throw new IOException("区域尾部异常");
            long start = 4096L * list.getLast().offset;
            try (var in = FileChannel.open(file, READ)) {
                var prefix = ByteBuffer.allocate(5);
                in.position(start);
                while (prefix.hasRemaining()) if (in.read(prefix) < 0) throw new EOFException();
                int length = prefix.getInt(0);
                if (length < 1 || start + 4 + length != size || (length == 1 && (prefix.get(4) & 128) == 0))
                    throw new IOException("末区块长度异常");
            }
        }
        return list;
    }

    private static String tailHash(Path file, long size) throws IOException {
        var sector = ByteBuffer.allocate(4096);
        long start = (size - 1) & ~4095L;
        sector.limit((int)(size - start));
        try (var in = FileChannel.open(file, READ)) {
            in.position(start);
            while (sector.hasRemaining()) if (in.read(sector) < 0) throw new EOFException();
        }
        return SqliteBlobStore.sha256(sector.array()).toHex();
    }

    /** Only a queued server stop can account for zero padding appended by Minecraft. */
    public Plan afterClose(Plan before) throws IOException {
        Plan after = preview(before.selection);
        if (before.files.size() != after.files.size()) throw new IOException("停服时区域文件列表变化");
        for (int i = 0; i < before.files.size(); i++) {
            Entry a = before.files.get(i), b = after.files.get(i);
            if (a.equals(b)) continue;
            if (a.tail.isEmpty() || !a.relative.equals(b.relative) || !a.header.equals(b.header)
                    || b.size != ((a.size + 4095) & ~4095L)
                    || !a.tail.equals(tailHash(world.resolve(b.relative), b.size)))
                throw new IOException("停服时区域发生变化，请重新确认");
        }
        return after;
    }

    public Plan preview(Selection area) throws IOException {
        var entries = new ArrayList<Entry>();
        var base = dimension(area.dim);
        int[] counts = new int[3];
        String[] layers = {"region", "entities", "poi"};
        for (int layer = 0; layer < layers.length; layer++) {
            if ((layer == 1 && !area.entities) || (layer == 2 && !area.poi)) continue;
            Path folder = base.resolve(layers[layer]);
            if (Files.notExists(folder)) continue;
            safe(folder);
            var external = new HashMap<String,Sector>();
            for (int rx = area.x1 >> 5; rx <= area.x2 >> 5; rx++) {
                for (int rz = area.z1 >> 5; rz <= area.z2 >> 5; rz++) {
                    Path file = folder.resolve("r." + rx + "." + rz + ".mca");
                    if (Files.notExists(file)) continue;
                    safe(file);
                    var attr = Files.readAttributes(file, BasicFileAttributes.class);
                    if (!attr.isRegularFile()) throw new IOException("区域文件类型异常");
                    byte[] header = AnvilRegionReader.readHeader(file);
                    var coords = AnvilRegionReader.parseRegionCoords(file);
                    long keep = 8192;
                    int removed = 0;
                    for (var s : sectors(file, header, attr.size())) {
                        int x = coords.chunkX(s.index), z = coords.chunkZ(s.index);
                        if (area.includes(x,z)) {
                            removed++;
                            if (s.count == 1) external.put("c." + x + "." + z + ".mcc",s);
                        } else keep += 4096L * s.count;
                    }
                    boolean full = area.includes(rx*32,rz*32) && area.includes(rx*32+31,rz*32+31);
                    if (removed == 0 && !full) continue;
                    counts[layer] += removed;
                    entries.add(new Entry(world.relativize(file).toString(), attr.size(), attr.lastModifiedTime().toMillis(),
                            SqliteBlobStore.sha256(header).toHex(), keep == 8192 ? 0 : keep,
                            attr.size() % 4096 == 0 ? "" : tailHash(file, attr.size())));
                }
            }
            // Only match sidecars for selected one-sector stubs. Bound directory enumeration.
            if (!external.isEmpty()) {
                var candidates = new ArrayList<Path>();
                if (external.size() <= 32) {
                    for (String key : external.keySet()) {
                        Path path = folder.resolve(key);
                        if (!Files.notExists(path)) candidates.add(path);
                    }
                } else {
                    try (var paths = Files.newDirectoryStream(folder)) {
                        int visited = 0;
                        for (Path path : paths) {
                            if (++visited > 16384) throw new IOException("单目录过大，请分批离线处理");
                            if (external.containsKey(path.getFileName().toString())) candidates.add(path);
                        }
                    }
                }
                for (Path path : candidates) {
                    var candidate = external.get(path.getFileName().toString());
                    if (candidate == null) continue;
                    var match = EXTERNAL.matcher(path.getFileName().toString());
                    if (!match.matches()) continue;
                    int rx = Integer.parseInt(match.group(1)) >> 5, rz = Integer.parseInt(match.group(2)) >> 5;
                    if (!stub(folder.resolve("r." + rx + "." + rz + ".mca"),candidate.offset)) continue;
                    safe(path);
                    var attr = Files.readAttributes(path, BasicFileAttributes.class);
                    if (!attr.isRegularFile()) throw new IOException("外部区块类型异常");
                    entries.add(new Entry(world.relativize(path).toString(), attr.size(), attr.lastModifiedTime().toMillis(), "", 0, ""));
                }
            }
        }
        if (entries.size() > 4096) throw new IOException("外部区块文件过多，请缩小范围");
        entries.sort(Comparator.comparing(Entry::relative));
        return new Plan(area, List.copyOf(entries), counts[0], counts[1], counts[2],
                entries.stream().mapToLong(Entry::size).sum(), entries.stream().mapToLong(Entry::compacted).sum(),
                (int) entries.stream().filter(f -> f.compacted == 0).count());
    }

    private static void pause(int millis) throws InterruptedIOException {
        try { Thread.sleep(millis); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("清理已中断");
        }
    }

    private static void write(FileChannel out, ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) out.write(bytes);
    }

    private static void compact(Path src, Path tmp, Selection area, Entry entry) throws IOException {
        var coords = AnvilRegionReader.parseRegionCoords(src);
        byte[] header = AnvilRegionReader.readHeader(src);
        var next = ByteBuffer.allocate(8192);
        var buffer = ByteBuffer.allocate(255 * 4096);
        try (var in = FileChannel.open(src, READ); var out = FileChannel.open(tmp, WRITE, CREATE_NEW)) {
            out.position(8192);
            long lastPause = 0;
            for (var sector : sectors(src, header, entry.size)) {
                int slot = sector.index;
                if (area.includes(coords.chunkX(slot),coords.chunkZ(slot))) continue;
                next.putInt(slot * 4, ((int)(out.position() / 4096) << 8) | sector.count);
                next.putInt(4096 + slot * 4, AnvilRegionReader.getTimestamp(header, slot));
                buffer.clear().limit(4096 * sector.count);
                in.position(4096L * sector.offset);
                while (buffer.hasRemaining()) {
                    if (in.read(buffer) >= 0) continue;
                    if (buffer.position() < 5 || buffer.getInt(0) != buffer.position() - 4)
                        throw new EOFException();
                    while (buffer.hasRemaining()) buffer.put((byte)0);
                }
                int length = buffer.getInt(0);
                if (length < 1 || length > buffer.limit() - 4) throw new IOException("保留区块长度异常");
                write(out,buffer.flip());
                if (out.position() - lastPause >= 4L << 20) {
                    pause(area.delayMs);
                    lastPause = out.position();
                }
            }
            if (out.position() != entry.compacted) throw new IOException("整理长度校验失败");
            write(out.position(0), next);
            out.force(true);
        }
    }

    private Path journal() { return world.resolve(".forkworld-cleanup.lock"); }
    private static Path temp(Path path, UUID id) { return path.resolveSibling(path.getFileName()+"."+id+".tmp"); }

    private static void persist(Path path, Object data) throws IOException {
        try (var out = FileChannel.open(path, WRITE, CREATE_NEW)) {
            write(out, java.nio.charset.StandardCharsets.UTF_8.encode(JSON.toJson(data)));
            out.force(true);
        }
    }

    private static void copyChecked(Path src, Path dest, int delay) throws IOException {
        try (var in = FileChannel.open(src,READ); var out = FileChannel.open(dest,CREATE_NEW,WRITE)) {
            long pos = 0;
            while (pos < in.size()) {
                long n = in.transferTo(pos, 4L << 20, out);
                if (n <= 0) throw new EOFException();
                pos += n;
                pause(delay);
            }
            out.force(true);
        }
        if (Files.mismatch(src,dest) != -1) throw new IOException("原档备份校验失败");
    }

    @FunctionalInterface public interface Guard { void check(Selection selection) throws IOException; }

    /** Stage the entire batch before committing. No changes are made if any header or protection changed. */
    public Result apply(Plan expected, Guard guard, Consumer<String> progress) throws IOException {
        return apply(expected,guard,progress,false);
    }

    public Result apply(Plan expected, Guard guard, Consumer<String> progress, boolean release) throws IOException {
        try (var channel = FileChannel.open(world.resolve("session.lock"), CREATE, WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = channel.tryLock()) {
            if (lock == null) throw new IOException("世界正在使用，请停服");
            if (Files.exists(journal())) throw new IOException("存在未完成的清理，请先回滚");
            var area = expected.selection;
            guard.check(area);
            if (expected.files.isEmpty() || !expected.equals(preview(area))) throw new IOException("预览后区域变化，请重新确认");
            Files.createDirectories(backups);
            safe(backups);
            long reserve = 16L << 20;
            if (Files.getFileStore(world).getUsableSpace() < expected.retainedBytes + reserve ||
                    (separate && Files.getFileStore(backups).getUsableSpace() < expected.originalBytes + reserve))
                throw new IOException("可用空间不足以安全暂存");
            UUID id = UUID.randomUUID();
            Path folder = Files.createDirectory(backups.resolve(id.toString()));
            persist(folder.resolve("plan.json"),expected);
            var paths = expected.files.stream().map(Entry::relative).toList();
            Path marker = temp(journal(),id);
            Path staging = world.resolve(".forkworld-staging.lock");
            if (Files.exists(staging)) throw new IOException("存在未完成的暂存");
            persist(marker,new Journal(world.toString(),folder.toString(),paths));
            if (Files.size(marker) > (4 << 20)) throw new IOException("清理日志过大，请缩小范围");
            Files.move(marker,staging,ATOMIC_MOVE);
            boolean committed = false;
            try {
                int done = 0;
                for (var f : expected.files) {
                    progress.accept("暂存 " + (++done) + "/" + paths.size());
                    Path path = world.resolve(f.relative), original = folder.resolve(f.relative);
                    Files.createDirectories(original.getParent());
                    if (separate) copyChecked(path,original,area.delayMs);
                    else Files.createLink(original,path);
                    if (f.compacted > 0) compact(path,temp(path,id),area,f);
                    pause(area.delayMs);
                }
                guard.check(area);
                if (!expected.equals(preview(area))) throw new IOException("暂存期间区域发生变化");
                progress.accept("提交 " + paths.size() + " 个文件");
                Files.move(staging,journal(),ATOMIC_MOVE);
                try {
                    for (var f : expected.files) {
                        Path path = world.resolve(f.relative);
                        if (f.compacted == 0) Files.delete(path);
                        else Files.move(temp(path,id),path,ATOMIC_MOVE,REPLACE_EXISTING);
                    }
                    Files.delete(journal());
                    committed = true;
                } catch (IOException | RuntimeException error) {
                    recoverInterrupted(world);
                    throw error;
                }
                // Only remove originals of this exact transaction, and only AFTER the rollback journal is retired.
                if (release) {
                    try {
                        for (String key : paths) Files.delete(folder.resolve(key));
                        return new Result("",expected.saved(),paths.size());
                    } catch (IOException e) {
                        return new Result("部分未释放，请检查 " + folder,expected.saved(),paths.size());
                    }
                }
                return new Result(folder.toString(),expected.saved(),paths.size());
            } finally {
                if (!committed && !Files.exists(journal())) {
                    for (String key : paths) {
                        Path target = world.resolve(key), original = folder.resolve(key);
                        Files.deleteIfExists(temp(target,id));
                        // Unlink only an alias of a still-live world file, never an independent backup.
                        if (Files.exists(original) && Files.exists(target) && Files.isSameFile(original,target))
                            Files.delete(original);
                    }
                    Files.deleteIfExists(staging);
                }
            }
        } catch (java.nio.channels.OverlappingFileLockException e) {
            throw new IOException("世界正在使用，请停服",e);
        }
    }

    public void recoverOffline() throws IOException {
        if (Files.notExists(journal()) && Files.notExists(world.resolve(".forkworld-staging.lock"))) return;
        try (var channel = FileChannel.open(world.resolve("session.lock"),CREATE,WRITE,LinkOption.NOFOLLOW_LINKS);
             var lock = channel.tryLock()) {
            if (lock == null) throw new IOException("正在使用的世界不能回滚");
            recoverInterrupted(world);
        }
    }

    /** Caller owns Minecraft's exclusive session lock. A crash during commit always rolls back. */
    public static void recoverInterrupted(Path root) throws IOException {
        Path world = root.toRealPath(), marker = world.resolve(".forkworld-cleanup.lock");
        boolean staged = Files.notExists(marker);
        if (staged) marker = world.resolve(".forkworld-staging.lock");
        if (Files.notExists(marker)) return;
        safe(marker);
        if (Files.size(marker) > (4 << 20)) throw new IOException("清理日志过大");
        var j = JSON.fromJson(Files.readString(marker), Journal.class);
        if (!world.toString().equals(j.world)) throw new IOException("清理日志世界路径不匹配");
        Path folder = Path.of(j.backup);
        if (!folder.isAbsolute() || folder.normalize().startsWith(world)) throw new IOException("非法备份目录");
        safe(folder);
        UUID id = UUID.fromString(folder.getFileName().toString());
        for (String key : j.paths) {
            Path dest = world.resolve(key).normalize(), original = folder.resolve(key).normalize();
            String name = dest.getFileName().toString();
            if (Path.of(key).isAbsolute() || !Path.of(key).normalize().equals(Path.of(key)) ||
                    !dest.startsWith(world) || !original.startsWith(folder) ||
                    !Set.of("region","entities","poi").contains(dest.getParent().getFileName().toString()) ||
                    !(AnvilRegionReader.isRegionFileName(name) || EXTERNAL.matcher(name).matches()))
                throw new IOException("非法清理日志路径");
            safe(dest.getParent());
            Path tmp = temp(dest,id);
            Files.deleteIfExists(tmp);
            if (staged) {
                if (Files.exists(original)) safe(original);
                continue;
            }
            safe(original);
            if (Files.exists(dest) && Files.isSameFile(original,dest)) continue;
            if (Files.getFileStore(original).equals(Files.getFileStore(world))) Files.createLink(tmp, original);
            else copyChecked(original,tmp,0);
            Files.move(tmp,dest,ATOMIC_MOVE,REPLACE_EXISTING);
        }
        Files.delete(marker);
        // A rolled-back hard link aliases a live region. Do not leave it looking like a backup.
        for (String key : j.paths) {
            Path original = folder.resolve(key), dest = world.resolve(key);
            if (Files.exists(original) && Files.exists(dest) && Files.isSameFile(original,dest))
                Files.deleteIfExists(original);
        }
    }
}
