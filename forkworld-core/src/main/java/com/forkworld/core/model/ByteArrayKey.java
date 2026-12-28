package com.forkworld.core.model;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * Immutable byte-array wrapper usable as a Map/Set key for SHA-256 digests.
 */
public final class ByteArrayKey implements Comparable<ByteArrayKey> {
    @Override
    public int compareTo(ByteArrayKey other) {
        return Arrays.compareUnsigned(bytes, other.bytes);
    }

    private static final HexFormat HEX = HexFormat.of();

    private final byte[] bytes;
    private final int hashCode;

    public ByteArrayKey(byte[] bytes) {
        this.bytes = bytes.clone();
        this.hashCode = Arrays.hashCode(this.bytes);
    }

    public byte[] bytes() {
        return bytes.clone();
    }

    public String toHex() {
        return HEX.formatHex(bytes);
    }

    public static ByteArrayKey fromHex(String hex) {
        return new ByteArrayKey(HEX.parseHex(hex));
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ByteArrayKey other)) return false;
        return Arrays.equals(this.bytes, other.bytes);
    }

    @Override
    public int hashCode() {
        return hashCode;
    }

    @Override
    public String toString() {
        String h = toHex();
        return h.length() > 12 ? h.substring(0, 12) : h;
    }
}
