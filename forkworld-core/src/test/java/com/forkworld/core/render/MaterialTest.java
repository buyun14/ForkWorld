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

    @Test void pngSubRoundTripAndAdjacentShading() throws Exception {
        int[] colors = {0xff0000, 0x00ff00, 0x0000ff, 0x123456, 0xabcdef, 0x010203};
        var png = PngEncoder.encodeRgb(3, 2, colors);
        var image = ImageIO.read(new ByteArrayInputStream(png));
        for (int i = 0; i < colors.length; i++) assertEquals(colors[i], image.getRGB(i % 3, i / 3) & 0xffffff);
        var center = new ChunkTopDownRenderer.ChunkPixels(new int[256], new short[256]);
        java.util.Arrays.fill(center.rgb256(), 0x808080);
        var west = new ChunkTopDownRenderer.ChunkPixels(new int[256], new short[256]);
        west.heights256()[15] = 4;
        var shaded = ChunkTopDownRenderer.shade(center, null, west);
        assertTrue(shaded.rgb256()[0] < 0x808080);
        assertEquals(0x808080, shaded.rgb256()[1]);
        assertEquals(0x808080, center.rgb256()[0]);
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

    @Test void modelAwareIconsAnimatedCropAndIncrementalCache(@TempDir Path tmp) throws Exception {
        Path mods = Files.createDirectories(tmp.resolve("mods"));
        Path cacheDir = tmp.resolve("asset-cache");
        Path paletteOut = tmp.resolve(MaterialScanner.FILE);

        Path modA = mods.resolve("a.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(modA))) {
            entry(zip, "lang/zh_cn", "{\"item.test.tank\":\"流体罐\",\"block.test.machine\":\"机器\"}");
            entry(zip, "blockstates/machine", "{\"variants\":{\"\":{\"model\":\"test:block/machine\"}}}");
            entry(zip, "models/block/machine", "{\"parent\":\"minecraft:block/cube_all\",\"textures\":{\"all\":\"test:block/machine_tex\"}}");
            // MC 26.3 client item definition pointing to a block model
            entry(zip, "items/tank", "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"test:block/machine\"}}");
            // Animated vertical strip texture (16x32)
            zip.putNextEntry(new ZipEntry("assets/test/textures/block/machine_tex.png"));
            var strip = new BufferedImage(16, 32, BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) strip.setRGB(x, y, 0xff2288cc);
            for (int y = 16; y < 32; y++) for (int x = 0; x < 16; x++) strip.setRGB(x, y, 0xffcc2222);
            ImageIO.write(strip, "png", zip);
            zip.closeEntry();
        }

        try (var cache = new ModAssetCache(cacheDir, paletteOut, mods)) {
            assertTrue(cache.status().enabled());
            assertTrue(cache.status().stale());

            var first = cache.scan(0, false);
            assertEquals(1, first.jarCount());
            assertEquals(1, first.rescannedJars());
            assertEquals(2, first.nameCount());
            assertTrue(first.iconCount() >= 1);
            assertEquals(1, first.colorCount());
            assertFalse(cache.status().stale());
            assertTrue(Files.isRegularFile(paletteOut));

            // Cropped frame 0 icon should be 16x16 PNG
            byte[] icon = cache.readIconPng("test:tank");
            assertNotNull(icon);
            var img = ImageIO.read(new ByteArrayInputStream(icon));
            assertEquals(16, img.getWidth());
            assertEquals(16, img.getHeight());
            assertEquals(0xff2288cc, img.getRGB(0, 0));

            // Warm scan skips unchanged JAR
            var warm = cache.scan(0, false);
            assertEquals(0, warm.rescannedJars());

            // Custom catalog overlay and clear
            var st1 = cache.importCustomCatalog("{\"names\":{\"minecraft:stone\":\"石头\"}}".getBytes(StandardCharsets.UTF_8));
            assertEquals(1, st1.customNameCount());
            assertTrue(new String(cache.readNamesJson(), StandardCharsets.UTF_8).contains("石头"));
            var st2 = cache.clearCustomCatalog();
            assertEquals(0, st2.customNameCount());
            assertFalse(new String(cache.readNamesJson(), StandardCharsets.UTF_8).contains("minecraft:stone"));

            // Bad icon ID rejected
            assertThrows(IllegalArgumentException.class, () -> cache.readIconPng("../evil:path"));

            // Removing mod marks stale and prunes old cache on rescan
            Files.delete(modA);
            assertTrue(cache.status().stale());
            var afterRemove = cache.scan(0, false);
            assertEquals(0, afterRemove.jarCount());
            assertEquals(0, afterRemove.iconCount());
        }
    }
}
