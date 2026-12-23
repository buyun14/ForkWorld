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
