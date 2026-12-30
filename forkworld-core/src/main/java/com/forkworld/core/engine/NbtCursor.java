package com.forkworld.core.engine;

import java.io.*;

/** Bounded, read-only cursor shared by the lightweight chunk probes. */
class NbtCursor {
    final DataInputStream in;

    NbtCursor(byte[] raw) {
        in = new DataInputStream(new ByteArrayInputStream(raw));
    }

    static void require(boolean ok) throws IOException {
        if(!ok) throw new IOException("Unsupported chunk layout");
    }
    int count() throws IOException {
        int n=in.readInt();
        require(n>=0 && n<=in.available());
        return n;
    }
    void skip(int type,int depth) throws IOException {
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
