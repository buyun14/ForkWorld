package com.forkworld.core;

import com.forkworld.core.anvil.*;
import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.engine.ForkWorldRepository.*;
import com.forkworld.core.model.*;
import com.forkworld.core.scanner.DirtyHint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AtlasTest {
    private static AnvilRegionReader.ChunkEntry chunk(int slot,long ticks,String block) throws IOException {
        var bytes=new ByteArrayOutputStream();
        var out=new DataOutputStream(bytes);
        out.writeByte(10); out.writeUTF("");
        out.writeByte(3); out.writeUTF("xPos"); out.writeInt(slot-32);
        out.writeByte(3); out.writeUTF("zPos"); out.writeInt(0);
        out.writeByte(4); out.writeUTF("InhabitedTime"); out.writeLong(ticks);
        out.writeByte(9); out.writeUTF("block_entities"); out.writeByte(10); out.writeInt(0);
        out.writeByte(9); out.writeUTF("sections"); out.writeByte(10); out.writeInt(1);
        out.writeByte(1); out.writeUTF("Y"); out.writeByte(-4);
        out.writeByte(10); out.writeUTF("block_states");
        out.writeByte(9); out.writeUTF("palette"); out.writeByte(8); out.writeInt(1); out.writeUTF(block);
        out.write(new byte[3]);
        return new AnvilRegionReader.ChunkEntry(slot,2,100,bytes.toByteArray());
    }

    @Test void sparseRestoreKeepsMissingSlots(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world");
        String dim = "minecraft:overworld";
        var slots = new HashMap<Integer,AnvilRegionReader.ChunkEntry>();
        for (int i=0; i<58; i++) {
            int slot = (i/8)*32+i%8;
            slots.put(slot,chunk(slot,0,"stone"));
        }
        AnvilRegionWriter.writeRegion(world.resolve("dimensions/minecraft/overworld/region/r.-1.0.mca"),slots);
        try (var repo = ForkWorldRepository.open(tmp.resolve("test.db"))) {
            repo.backup(world,BackupOptions.defaults("main","restore"),DirtyHint.empty(),EnvironmentManifest.unknown());
            var missing = repo.missingTerrain("1",dim,-32,0,-25,7);
            assertEquals(6,missing.size());
            for (int i=0;i<6;i++) assertArrayEquals(new int[]{-30+i,7},missing.get(i));
            assertEquals(64,repo.missingTerrain("1",dim,0,0,7,7).size());
            var target = new HashMap<Integer,AnvilRegionReader.ChunkEntry>();
            for (int i=0;i<64;i++) {
                int slot = (i/8)*32+i%8;
                target.put(slot,chunk(slot,0,"gold_block"));
            }
            var original = Map.copyOf(target);
            repo.loadTerrainSelection("1",dim,-32,0,-25,7,missing,(x,z,raw) -> {
                int slot = AnvilRegionReader.slotIndex(x,z);
                target.put(slot,new AnvilRegionReader.ChunkEntry(slot,2,100,raw));
            });
            Path copy = tmp.resolve("copy/r.-1.0.mca");
            AnvilRegionWriter.writeRegion(copy,target);
            var actual = AnvilRegionReader.readChunks(copy,null).chunks();
            assertEquals(64,actual.size());
            for (int slot : original.keySet()) {
                assertArrayEquals(slots.getOrDefault(slot,original.get(slot)).rawBytes(),actual.get(slot).rawBytes());
            }
        }
    }

    @Test void readViewsFollowCommitsAndRespectTileEdges(@TempDir Path tmp) throws Exception {
        Path world = tmp.resolve("world");
        String dim = "minecraft:overworld";
        Path region = world.resolve("dimensions/minecraft/overworld/region/r.-1.0.mca");
        var opts = new BackupOptions("main","manual","",true,3,50);
        try (var repo = ForkWorldRepository.open(tmp.resolve("test.db"))) {
            repo.setViewCacheMiB(8);
            AnvilRegionWriter.writeRegion(region, Map.of(0,chunk(0,0,"air"),15,chunk(15,0,"air")));
            repo.backup(world,opts,DirtyHint.empty(),EnvironmentManifest.unknown());
            assertEquals(1, repo.stats().snapshotCount());
            assertEquals(2, repo.listRegionChunks("1",dim).size());
            AnvilRegionWriter.writeRegion(region, Map.of(0,chunk(0,0,"stone"),16,chunk(16,0,"air")));
            repo.backup(world,opts,DirtyHint.empty(),EnvironmentManifest.unknown());
            assertEquals(2, repo.stats().snapshotCount());
            assertTrue(repo.listRegionChunks("2",dim).stream().allMatch(c -> c.rawSize() > 0));
            var tile = repo.readTileChunkNbts("2",dim,-2,0);
            assertEquals(1, tile.size());
            assertArrayEquals(repo.readChunkRawBytes("2","region",dim,-32,0).orElseThrow().rawNbt(),
                    tile.get(com.forkworld.core.render.ChunkTopDownRenderer.packKey(-32,0)));
            assertTrue(repo.readTileChunkNbts("2",dim,0,0).isEmpty());
            var full = repo.diffDimensionChunks("1","2",dim);
            for (int tx = -2; tx <= 0; tx++) {
                var changes = repo.tileChanges("1","2",dim,tx,0);
                var expected = new HashMap<Long,ChunkDiffEntry.DiffStatus>();
                for (var e : full) {
                    if ((e.chunkX() >> 4) == tx && e.status() != ChunkDiffEntry.DiffStatus.UNCHANGED)
                        expected.put(com.forkworld.core.render.ChunkTopDownRenderer.packKey(e.chunkX(),e.chunkZ()),e.status());
                }
                assertEquals(expected, changes);
            }
            repo.setViewCacheMiB(0);
            assertEquals(full, repo.diffDimensionChunks("1","2",dim));
        }
    }

    @Test void selectiveExport(@TempDir Path tmp) throws Exception {
        Path world=tmp.resolve("world"), out=tmp.resolve("copy");
        String region="dimensions/minecraft/overworld/region/r.-1.0.mca";
        var opts=new BackupOptions("main","manual","",true,3,50);
        try(var repo=ForkWorldRepository.open(tmp.resolve("test.db"))) {
            AnvilRegionWriter.writeRegion(world.resolve(region),Map.of(0,chunk(0,0,"air"),1,chunk(1,0,"air")));
            repo.backup(world,opts,DirtyHint.empty(),EnvironmentManifest.unknown());
            var entries=new HashMap<Integer,AnvilRegionReader.ChunkEntry>();
            for(int i=0;i<7;i++) entries.put(i,chunk(i,i==0||i==2?5:0,i==1?"stone":"air"));
            entries.put(7,new AnvilRegionReader.ChunkEntry(7,2,100,new byte[]{10,0}));
            AnvilRegionWriter.writeRegion(world.resolve(region),entries);
            for(String type:List.of("poi","entities")) {
                int i=type.equals("poi")?3:4;
                AnvilRegionWriter.writeRegion(world.resolve(region.replace("/region/","/"+type+"/")),Map.of(i,entries.get(i)));
            }
            repo.backup(world,opts,DirtyHint.empty(),EnvironmentManifest.unknown());
            var a=repo.atlas("1","2","minecraft:overworld");
            int[] kinds=new int[8];
            for(int[] row:a.rows()) kinds[row[0]+32]=row[2];
            assertArrayEquals(new int[]{1,2,4,3,3,5,5,6},kinds);
            var zones=List.of(new Zone(-27,0,-27,0,"protect"),new Zone(-32,0,0,0,"trim"));
            var plan=new Plan(a.base(),a.head(),a.dimension(),zones);
            assertThrows(IOException.class,()->repo.exportPlan("1","2",new Plan("wrong",a.head(),a.dimension(),zones),out));
            assertThrows(IOException.class,()->repo.exportPlan("1","2",plan,world));
            assertEquals(9,repo.exportPlan("1","2",plan,out).restoredChunks());
            var present=AnvilRegionReader.getPresentSlots(AnvilRegionReader.readHeader(out.resolve(region)));
            assertTrue(present.get(5));
            assertFalse(present.get(6));
            assertEquals(10,repo.restore("2",tmp.resolve("complete"),null).restoredChunks());
            assertTrue(AnvilRegionReader.getPresentSlots(AnvilRegionReader.readHeader(world.resolve(region))).get(6));
            var p=repo.policies();
            p.add(a.dimension(),"base",zones.get(0),0,0);
            p.add(a.dimension(),"route",zones.get(1),1,1);
            assertThrows(IOException.class,()->p.checkHot(a.dimension(),-28,0,-27,0));
            p.checkHot("minecraft:the_nether",-28,0,-27,0);
            assertEquals(9,p.export(a.dimension(),1,2,tmp.resolve("manual")).restoredChunks());
            p.runDue(1,2,tmp.resolve("jobs"));
            assertFalse(Files.exists(tmp.resolve("jobs")));
            long now=System.currentTimeMillis()+90000000L;
            p.runDue(now,2,tmp.resolve("jobs"));
            assertTrue(Files.exists(tmp.resolve("jobs/atlas-2-2-"+now).resolve(region)));
            p.runDue(now+1,2,tmp.resolve("jobs"));
            assertFalse(Files.exists(tmp.resolve("jobs/atlas-2-2-"+(now+1))));
            p.mark(a.dimension(),-26,0,true);
            p.mark(a.dimension(),-26,0,false);
            assertThrows(IOException.class,()->p.export(a.dimension(),1,2,tmp.resolve("blocked")));
        }
        try(var repo=ForkWorldRepository.open(tmp.resolve("test.db"))) {
            var p=repo.policies();
            assertEquals(2,p.rules(null).size());
            assertTrue(p.built("minecraft:overworld",-26,0));
            var activity=p.activity("minecraft:overworld").getFirst();
            assertEquals(1,activity[2]);
            assertEquals(1,activity[3]);
            p.delete(1);
            assertEquals(1,p.rules(null).size());
        }
    }
}
