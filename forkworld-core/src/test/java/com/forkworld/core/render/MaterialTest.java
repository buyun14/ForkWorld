package com.forkworld.core.render;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Map;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;

class MaterialTest {
    private static void entry(ZipOutputStream zip, String path, String text) throws IOException {
        zip.putNextEntry(new ZipEntry("assets/test/" + path + ".json"));
        zip.write(text.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static void texture(ZipOutputStream zip, String name, int rgb) throws IOException {
        zip.putNextEntry(new ZipEntry("assets/test/textures/block/" + name + ".png"));
        var image = new BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0xff000000 | rgb);
        image.setRGB(1, 0, 0x00ffffff);
        ImageIO.write(image, "png", zip);
        zip.closeEntry();
    }

    private static void fixture(Path jar, int primary) throws IOException {
        var nested = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(nested)) {
            entry(zip,"blockstates/cloud", """
                    {"variants":{"":[{"model":"test:block/a","weight":3},{"model":"test:block/b"}]}}
                    """);
            entry(zip,"blockstates/rock", """
                    {"multipart":[{"apply":{"model":"test:block/a"}}]}
                    """);
            entry(zip,"models/block/base", """
                    {"textures":{"top":"#surface"},"elements":[{"faces":{"up":{"texture":"#top"}}}]}
                    """);
            entry(zip,"models/block/a", """
                    {"parent":"test:block/base","textures":{"surface":{"sprite":"test:block/red"}}}
                    """);
            entry(zip,"models/block/b", """
                    {"parent":"minecraft:block/cube_all","textures":{"all":"test:block/blue"}}
                    """);
            texture(zip,"red",primary);
            texture(zip,"blue",0x0000ff);
        }
        try (var zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("META-INF/jarjar/pack.jar"));
            zip.write(nested.toByteArray());
        }
    }

    @Test void nestedModelsAndCache(@TempDir Path tmp) throws Exception {
        Path jar = tmp.resolve("planet.jar"), out = tmp.resolve(MaterialScanner.FILE);
        fixture(jar, 0xff0000);
        var first = MaterialScanner.generate(tmp, out, 0);
        assertEquals(0xbf0040, first.colors().get("test:cloud"));
        assertEquals(0xff0000, first.colors().get("test:rock"));
        assertEquals(first, MaterialScanner.generate(jar, out, 0));
        fixture(jar, 0x00ff00);
        assertEquals(0x00ff00, MaterialScanner.generate(jar, out, 0).colors().get("test:rock"));
        Files.writeString(jar, "bad archive");
        assertThrows(IOException.class, () -> MaterialScanner.generate(jar, out, 0));
        assertEquals(0x00ff00, MaterialScanner.read(out).colors().get("test:rock"));
    }

    @Test void itemCatalogPrefersChineseAndRefusesOverwrite(@TempDir Path tmp) throws Exception {
        Path jar = tmp.resolve("items.jar"), catalog = tmp.resolve("items.json");
        try (var zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            entry(zip,"lang/en_us", "{\"item.test.key\":\"Key\"}");
            entry(zip,"lang/zh_cn", """
                    {"item.test.key":"钥匙","dimension.test.key":"钥匙世界","entity.test.key":"钥匙精灵",
                     "planet.test.moon":"卫星","data_component_type.test.fuel":"燃料"}
                    """);
            zip.putNextEntry(new ZipEntry("assets/test/textures/item/key.png"));
            ImageIO.write(new BufferedImage(16,16,BufferedImage.TYPE_INT_ARGB), "png", zip);
            zip.closeEntry();
        }
        MaterialScanner.itemCatalog(jar, catalog, 0);
        String text = Files.readString(catalog);
        var data = com.google.gson.JsonParser.parseString(text).getAsJsonObject();
        assertEquals("钥匙", data.getAsJsonObject("names").get("test:key").getAsString());
        assertEquals("钥匙世界", data.getAsJsonObject("dimensions").get("test:key").getAsString());
        assertEquals("卫星", data.getAsJsonObject("dimensions").get("test:moon").getAsString());
        assertEquals("钥匙精灵", data.getAsJsonObject("entities").get("test:key").getAsString());
        assertEquals("燃料", data.getAsJsonObject("components").get("test:fuel").getAsString());
        assertTrue(text.contains("iVBOR"));
        assertThrows(FileAlreadyExistsException.class, () -> MaterialScanner.itemCatalog(jar,catalog,0));
    }

    @Test void packedHeights() {
        for (int bits = 5; bits <= 10; bits++) {
            int n = 64 / bits;
            long[] packed = new long[(255 / n) + 1];
            assertEquals(bits, ChunkTopDownRenderer.heightBits(packed.length));
            for (int i = 0; i < 256; i++) packed[i/n] |= (long) ((i*7) % (1<<bits)) << (i%n*bits);
            for (int i = 0; i < 256; i++)
                assertEquals((i*7) % (1<<bits), ChunkTopDownRenderer.getHeightmapValue(packed,i,bits));
        }
        assertEquals(0, ChunkTopDownRenderer.heightBits(52));
    }

    @Test void compoundBlockNames() throws Exception {
        for (String key : new String[]{"id","Name",""}) {
            var buf = new ByteArrayOutputStream();
            var out = new DataOutputStream(buf);
            out.writeByte(10); out.writeUTF("");
            out.writeByte(3); out.writeUTF("yPos"); out.writeInt(-12);
            out.writeByte(9); out.writeUTF("sections"); out.writeByte(10); out.writeInt(1);
            out.writeByte(1); out.writeUTF("Y"); out.writeByte(-12);
            out.writeByte(10); out.writeUTF("block_states");
            out.writeByte(9); out.writeUTF("palette"); out.writeByte(10); out.writeInt(1);
            out.writeByte(8); out.writeUTF(key); out.writeUTF("test:rock");
            out.writeByte(10); out.writeUTF("properties"); out.writeByte(0);
            out.write(new byte[4]);
            var pixels = ChunkTopDownRenderer.renderChunk16x16(buf.toByteArray(),false,Map.of("test:rock",0x123456));
            assertEquals(-177,pixels.heights256()[255]);
            assertEquals(0x123456,pixels.rgb256()[255]);
        }
    }
}
