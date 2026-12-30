package com.forkworld.core.engine;

import java.io.*;
import java.util.*;

/** Inspect raw section block_states (including properties), without reserializing NBT. */
final class TerrainProbe extends NbtCursor {
    private final byte[] raw;
    private final Map<Integer,byte[]> states = new TreeMap<>();
    long inhabited = -1;
    int blockEntities = -1;

    TerrainProbe(byte[] raw, int x, int z) throws IOException {
        super(raw);
        this.raw = raw;
        require(in.readUnsignedByte() == 10);
        in.readUTF();
        Set<String> keys = new HashSet<>();
        for (int t; (t=in.readUnsignedByte())!=0;) {
            String k=in.readUTF();
            require(keys.add(k));
            switch(k) {
                case "xPos" -> require(t==3 && in.readInt()==x);
                case "zPos" -> require(t==3 && in.readInt()==z);
                case "InhabitedTime" -> { require(t==4); inhabited=in.readLong(); }
                case "block_entities" -> {
                    require(t==9);
                    int type=in.readUnsignedByte();
                    blockEntities=count();
                    require(type==10 || blockEntities==0);
                    for(int i=0;i<blockEntities;i++) skip(type,0);
                }
                case "sections" -> {
                    require(t==9 && in.readUnsignedByte()==10);
                    int n=count();
                    for(int i=0;i<n;i++) section();
                }
                default -> skip(t,0);
            }
        }
        require(in.available()==0 && keys.contains("xPos") && keys.contains("zPos") && !states.isEmpty());
    }

    boolean sameBlocks(TerrainProbe other) {
        return states.keySet().equals(other.states.keySet()) &&
            states.entrySet().stream().allMatch(e -> Arrays.equals(e.getValue(),other.states.get(e.getKey())));
    }

    private void section() throws IOException {
        Integer y=null;
        byte[] blocks=null;
        for(int t;(t=in.readUnsignedByte())!=0;) {
            String k=in.readUTF();
            if(k.equals("Y")) {
                require(t==1 && y==null);
                y=(int)in.readByte();
            } else {
                int start=raw.length-in.available();
                skip(t,0);
                if(k.equals("block_states")) {
                    require(t==10 && blocks==null);
                    blocks=Arrays.copyOfRange(raw,start,raw.length-in.available());
                }
            }
        }
        if(blocks!=null) require(y!=null && states.put(y,blocks)==null);
    }
}
