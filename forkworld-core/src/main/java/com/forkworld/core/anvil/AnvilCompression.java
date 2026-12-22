package com.forkworld.core.anvil;

import net.jpountz.lz4.LZ4BlockInputStream;
import net.jpountz.lz4.LZ4BlockOutputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * Codec utilities matching Minecraft's Anvil RegionFileVersion formats.
 * Supports GZip (1), Zlib/Deflate (2), Uncompressed (3), and LZ4 Block (4).
 * Unknown/custom codec IDs (e.g. 127) are preserved verbatim without failing backup.
 */
public final class AnvilCompression {
    public static final int GZIP = 1;
    public static final int ZLIB = 2;
    public static final int NONE = 3;
    public static final int LZ4 = 4;
    public static final int EXTERNAL_FLAG = 0x80;

    private static final int COPY_BUFFER_SIZE = 8192;

    private AnvilCompression() {
    }

    public static boolean isExternal(byte compressionByte) {
        return (compressionByte & EXTERNAL_FLAG) != 0;
    }

    public static int stripExternalFlag(byte compressionByte) {
        return compressionByte & 0x7F;
    }

    public static boolean isKnownCodec(int codecId) {
        return codecId == GZIP || codecId == ZLIB || codecId == NONE || codecId == LZ4;
    }

    /**
     * Decompresses chunk payload bytes according to the Anvil compression ID.
     * For unknown codec IDs, returns a copy of the original payload so custom
     * mod codecs can still be archived and restored losslessly.
     */
    public static byte[] decompress(int codecId, byte[] compressed) throws IOException {
        return switch (codecId) {
            case GZIP -> readAll(new GZIPInputStream(new ByteArrayInputStream(compressed)));
            case ZLIB -> readAll(new InflaterInputStream(new ByteArrayInputStream(compressed)));
            case NONE -> compressed.clone();
            case LZ4 -> readAll(new LZ4BlockInputStream(new ByteArrayInputStream(compressed)));
            default -> compressed.clone();
        };
    }

    /**
     * Compresses raw uncompressed chunk bytes according to the Anvil compression ID.
     * For unknown codec IDs, returns a copy of the raw payload verbatim.
     */
    public static byte[] compress(int codecId, byte[] raw) throws IOException {
        if (codecId == NONE || !isKnownCodec(codecId)) {
            return raw.clone();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, raw.length / 2));
        try (OutputStream wrapped = wrapOutput(codecId, out)) {
            wrapped.write(raw);
        }
        return out.toByteArray();
    }

    private static OutputStream wrapOutput(int codecId, OutputStream out) throws IOException {
        return switch (codecId) {
            case GZIP -> new GZIPOutputStream(out);
            case ZLIB -> new DeflaterOutputStream(out);
            case LZ4 -> new LZ4BlockOutputStream(out);
            default -> out;
        };
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[COPY_BUFFER_SIZE];
            int n;
            while ((n = stream.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}
