package com.forkworld.core.render;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Tiny pure-Java 8-bit RGB PNG encoder (zero java.awt / X11 / fontconfig dependency).
 * Works reliably on minimal headless Linux server JREs.
 */
public final class PngEncoder {
    private static final byte[] PNG_SIG = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};

    private PngEncoder() {
    }

    /**
     * Encodes a row-major array of 0xRRGGBB pixels into PNG bytes.
     */
    public static byte[] encodeRgb(int width, int height, int[] rgbPixels) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(width * height / 2 + 256);
        out.write(PNG_SIG);

        // IHDR chunk
        ByteArrayOutputStream ihdr = new ByteArrayOutputStream(13);
        DataOutputStream ihdrOut = new DataOutputStream(ihdr);
        ihdrOut.writeInt(width);
        ihdrOut.writeInt(height);
        ihdrOut.writeByte(8); // bit depth
        ihdrOut.writeByte(2); // color type: RGB
        ihdrOut.writeByte(0); // compression
        ihdrOut.writeByte(0); // filter
        ihdrOut.writeByte(0); // interlace
        writeChunk(out, "IHDR", ihdr.toByteArray());

        // PNG Sub uses independent byte differences, modulo 256.
        int stride = 1 + width * 3;
        byte[] raw = new byte[stride * height];
        for (int y = 0; y < height; y++) {
            int rowOff = y * stride;
            raw[rowOff] = 1; // Sub
            int left = 0;
            int pOff = y * width;
            for (int x = 0; x < width; x++) {
                int rgb = rgbPixels[pOff + x];
                int dOff = rowOff + 1 + x * 3;
                raw[dOff] = (byte) ((rgb >>> 16) - (left >>> 16));
                raw[dOff + 1] = (byte) ((rgb >>> 8) - (left >>> 8));
                raw[dOff + 2] = (byte) (rgb - left);
                left = rgb;
            }
        }

        // Deflate scanlines
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        deflater.setInput(raw);
        deflater.finish();
        ByteArrayOutputStream idat = new ByteArrayOutputStream(raw.length / 2);
        byte[] buf = new byte[8192];
        while (!deflater.finished()) {
            int n = deflater.deflate(buf);
            idat.write(buf, 0, n);
        }
        deflater.end();
        writeChunk(out, "IDAT", idat.toByteArray());

        // IEND
        writeChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeInt(data.length);
        byte[] typeBytes = new byte[]{
                (byte) type.charAt(0),
                (byte) type.charAt(1),
                (byte) type.charAt(2),
                (byte) type.charAt(3)
        };
        dos.write(typeBytes);
        dos.write(data);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        dos.writeInt((int) crc.getValue());
    }
}
