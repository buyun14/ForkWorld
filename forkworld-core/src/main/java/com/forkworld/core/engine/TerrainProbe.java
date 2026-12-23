package com.forkworld.core.engine;

import java.io.*;
import java.util.*;

/** Inspect raw section block_states (including properties), without reserializing NBT. */
final class TerrainProbe {
    private final DataInputStream in;
    private final byte[] raw;
    private final Map<Integer,byte[]> states = new TreeMap<>();
    long inhabited = -1;
    int blockEntities = -1;

    TerrainProbe(byte[] raw, int x, int z) throws IOException {
        this.raw = raw;
        in = new DataInputStream(new ByteArrayInputStream(raw));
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

    private static void require(boolean ok) throws IOException {
        if(!ok) throw new IOException("Unsupported chunk layout");
    }
    private int count() throws IOException {
        int n=in.readInt();
        require(n>=0 && n<=in.available());
        return n;
    }
    private void skip(int type,int depth) throws IOException {
        require(depth<128);
        switch(type) {
            case 1 -> in.skipNBytes(1);
            case 2 -> in.skipNBytes(2);
            case 3,5 -> in.skipNBytes(4);
            case 4,6 -> in.skipNBytes(8);
            case 7,11,12 -> in.skipNBytes((long)count()*(type==7?1:type==11?4:8));
            case 8 -> in.skipNBytes(in.readUnsignedShort());
            case 9 -> {
                int item=in.readUnsignedByte(), n=count();
                for(int i=0;i<n;i++) skip(item,depth+1);
            }
            case 10 -> {
                for(int t;(t=in.readUnsignedByte())!=0;) {
                    in.skipNBytes(in.readUnsignedShort());
                    skip(t,depth+1);
                }
            }
            default -> throw new IOException("Invalid NBT type");
        }
    }
}
