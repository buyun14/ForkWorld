package com.forkworld.web;

import com.forkworld.core.anvil.AnvilRegionReader;
import com.forkworld.core.anvil.AnvilRegionWriter;
import com.forkworld.core.anvil.RegionCleanup;
import com.forkworld.core.anvil.RegionCleanup.Selection;
import com.forkworld.core.engine.ForkWorldRepository;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class CleanupTest {
    @TempDir Path tmp;
    private Path world, dim, file, backups;
    private RegionCleanup engine;
    private final Selection area = new Selection("unbound:jupiter",-32,0,-32,0,true,true,0);

    private static AnvilRegionReader.ChunkEntry chunk(int slot) {
        return new AnvilRegionReader.ChunkEntry(slot,2,300+slot,new byte[]{10,0,0,(byte)slot});
    }

    @BeforeEach void setup() throws Exception {
        tmp = tmp.toRealPath();
        world = Files.createDirectory(tmp.resolve("world"));
        Files.writeString(world.resolve("level.dat"),"fixture");
        dim = world.resolve("dimensions/unbound/jupiter");
        file = dim.resolve("region/r.-1.0.mca");
        AnvilRegionWriter.writeRegion(file,Map.of(0,chunk(0),1,chunk(1)));
        for (String layer : List.of("entities","poi"))
            AnvilRegionWriter.writeRegion(dim.resolve(layer+"/r.-1.0.mca"),Map.of(0,chunk(0)));
        backups = tmp.resolve("originals");
        engine = new RegionCleanup(world,backups);
    }

    @Test void compactsAndPreservesRawSectors() throws Exception {
        var orphan = Files.writeString(file.resolveSibling("c.-32.0.mcc"),"not referenced");
        var raw = Files.readAllBytes(file);
        var plan = engine.preview(area);
        assertEquals(1,plan.terrain());
        assertEquals(1,plan.entities());
        assertEquals(1,plan.poi());
        assertEquals(2,plan.removedFiles());
        assertEquals(7*4096,plan.saved());
        var result = engine.apply(plan,s->{},s->{});
        assertTrue(Files.exists(orphan));
        assertEquals(12288,Files.size(file));
        assertArrayEquals(Arrays.copyOfRange(raw,12288,16384),Arrays.copyOfRange(Files.readAllBytes(file),8192,12288));
        var remaining = AnvilRegionReader.readChunks(file,null).chunks();
        assertEquals(Set.of(1),remaining.keySet());
        assertEquals(301,remaining.get(1).timestamp());
        assertArrayEquals(raw,Files.readAllBytes(Path.of(result.backup()).resolve(world.relativize(file))));
        for (String layer : List.of("entities","poi")) assertTrue(Files.notExists(dim.resolve(layer+"/r.-1.0.mca")));
    }

    @Test void wholeRegionExternalAndOptionalLayers() throws Exception {
        byte[] data = new byte[1100000];
        new Random(82).nextBytes(data);
        AnvilRegionWriter.writeRegion(file,Map.of(0,new AnvilRegionReader.ChunkEntry(0,3,1,data)));
        var external = file.resolveSibling("c.-32.0.mcc");
        assertTrue(Files.isRegularFile(external));
        assertEquals(12288,Files.size(file));
        try (var channel = FileChannel.open(file,StandardOpenOption.WRITE)) { channel.truncate(8197); }
        var plan = engine.preview(new Selection(area.dim(),-32,0,-1,31,false,false,0));
        assertEquals(2,plan.removedFiles());
        var result = engine.apply(plan,s->{},s->{});
        assertTrue(Files.notExists(file));
        assertTrue(Files.notExists(external));
        assertTrue(Files.exists(dim.resolve("entities/r.-1.0.mca")));
        assertArrayEquals(data,Files.readAllBytes(Path.of(result.backup()).resolve(world.relativize(external))));
    }

    @Test void rejectLockedChangedDamagedOrOversize() throws Exception {
        var plan = engine.preview(area);
        try (var ch=FileChannel.open(world.resolve("session.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
             var lock=ch.lock()) {
            assertThrows(IOException.class,()->engine.apply(plan,s->{},s->{}));
        }
        var raw = Files.readAllBytes(file);
        ByteBuffer.wrap(raw).putInt(4096,999);
        Files.write(file,raw);
        assertThrows(IOException.class,()->engine.apply(plan,s->{},s->{}));
        ByteBuffer.wrap(raw).putInt(4,513);
        Files.write(file,raw);
        assertThrows(IOException.class,()->engine.preview(area));
        assertThrows(IllegalArgumentException.class,()->new Selection("a:../b",0,0,1,1,true,true,0));
        assertThrows(IllegalArgumentException.class,()->new Selection(area.dim(),0,0,4096,4096,true,true,0));
    }

    @Test void releaseNeedsSeparateConsentAndLeavesUnrelatedFiles() throws Exception {
        try (var repo=ForkWorldRepository.open(tmp.resolve("repo.db"))) {
            var manager=new CleanupManager(repo,world,backups,false);
            Files.createDirectories(backups);
            Path other=Files.writeString(backups.resolve("old-backup"),"keep");
            var token=manager.preview(area,true).get("token").toString();
            assertThrows(IllegalArgumentException.class,()->manager.confirm(token,"清理"));
            assertEquals(16384,Files.size(file));
            manager.confirm(manager.preview(area,true).get("token").toString(),"永久清理");
            assertEquals(12288,Files.size(file));
            assertEquals("keep",Files.readString(other));
            try (var paths=Files.walk(backups)) {
                assertTrue(paths.noneMatch(p->p.toString().endsWith(".mca")));
            }
        }
    }

    @Test void rollbackInterruptedCommitAndPreflightGuard() throws Exception {
        var raw=Files.readAllBytes(file);
        var plan=engine.preview(area);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(IOException.class,()->engine.apply(plan,s->{
            if (calls.incrementAndGet()==2) throw new IOException("guard changed");
        },ignored->{}));
        assertArrayEquals(raw,Files.readAllBytes(file));
        Path archive=backups.resolve(UUID.randomUUID().toString());
        List<String> paths=new ArrayList<>();
        for (var entry : plan.files()) {
            Path src=world.resolve(entry.relative()), dst=archive.resolve(entry.relative());
            Files.createDirectories(dst.getParent());
            Files.move(src,dst);
            paths.add(entry.relative());
        }
        Files.writeString(file,"interrupted");
        var marker=world.resolve(".forkworld-cleanup.lock");
        Files.writeString(marker,new com.google.gson.Gson().toJson(Map.of("world",world.toString(),
                "backup",archive.toString(),"paths",paths)));
        engine.recoverOffline();
        assertArrayEquals(raw,Files.readAllBytes(file));
        assertTrue(Files.notExists(marker));
        assertEquals(plan,engine.preview(area));
    }

    @Test void recordedBuildBlocksEvenWithoutExplicitProtection() throws Exception {
        try (var repo=ForkWorldRepository.open(tmp.resolve("repo.db"))) {
            var manager=new CleanupManager(repo,world,backups,true);
            repo.policies().mark(area.dim(),-32,0,true);
            assertThrows(IllegalArgumentException.class,()->manager.preview(area));
        }
    }

    @Test void rejectOccupiedSelectionAtShutdown() throws Exception {
        try (var repo=ForkWorldRepository.open(tmp.resolve("repo.db"))) {
            var manager=new CleanupManager(repo,world,backups,true);
            manager.confirm(manager.preview(area).get("token").toString(),"清理");
            assertThrows(IOException.class,()->manager.freeze(s->{ throw new IOException("player"); }));
            manager.afterStop(s->{});
            assertTrue(Files.notExists(backups));
        }
    }

    @Test void queueOnlyAtStopAndProtect() throws Exception {
        try (var repo=ForkWorldRepository.open(tmp.resolve("repo.db"))) {
            var manager=new CleanupManager(repo,world,backups,true);
            var token=manager.preview(area).get("token").toString();
            manager.confirm(token,"清理");
            assertThrows(IllegalArgumentException.class,()->manager.confirm(token,"清理"));
            manager.cancel(manager.status().get("id").toString());
            assertTrue(Files.notExists(backups));
            manager.confirm(manager.preview(area).get("token").toString(),"清理");
            repo.policies().add(area.dim(),"base",new ForkWorldRepository.Zone(-32,0,-32,0,"protect"),0,0);
            assertThrows(IOException.class,()->manager.freeze(s->{}));
            manager.afterStop(s->{});
            assertTrue(Files.notExists(backups));
            var other=new CleanupManager(repo,world,backups,true);
            assertThrows(IOException.class,()->other.preview(area));
        }
    }

    @Test void acceptOnlyCompleteRecordAndZeroPaddingAtStop() throws Exception {
        byte[] raw = Files.readAllBytes(file);
        int end = 12288 + 4 + ByteBuffer.wrap(raw).getInt(12288);
        Files.write(file, Arrays.copyOf(raw, end - 1));
        assertThrows(IOException.class, () -> engine.preview(area));
        Files.write(file, Arrays.copyOf(raw, end));
        var plan = engine.preview(area);
        raw[end] = 1;
        Files.write(file, raw);
        assertThrows(IOException.class, () -> engine.afterClose(plan));
        raw[end] = 0;
        Files.write(file, raw);
        assertThrows(IOException.class, () -> engine.apply(plan, s -> {}, s -> {}));
        engine.apply(engine.afterClose(plan), s -> {}, s -> {});
        assertEquals(Set.of(1), AnvilRegionReader.readChunks(file,null).chunks().keySet());
    }

    @Test void queueSurvivesPanelCloseAndUsesClosedWorld() throws Exception {
        CleanupManager manager;
        try (var repo=ForkWorldRepository.open(tmp.resolve("repo.db"))) {
            manager=new CleanupManager(repo,world,backups,true);
            manager.confirm(manager.preview(area).get("token").toString(),"清理");
            manager.freeze(s->{});
            assertEquals(16384,Files.size(file));
        }
        manager.afterStop(s->{});
        assertEquals(12288,Files.size(file));
    }
}
