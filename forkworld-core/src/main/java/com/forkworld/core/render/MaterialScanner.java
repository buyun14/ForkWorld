package com.forkworld.core.render;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Extract a static top-view color per mod block. No mod classes are loaded. */
public final class MaterialScanner implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(MaterialScanner.class);
    private static final Gson GSON = new Gson();
    private static final List<String> SLOTS = List.of("up", "top", "all", "end", "texture", "particle", "side");
    private static final List<String> ITEM_SLOTS = List.of(
            "layer0", "layer1", "all", "front", "side", "top", "up", "0", "texture", "particle");
    private final Map<String, ZipFile> assets = new HashMap<>();
    private final List<ZipFile> opened = new ArrayList<>();
    private final List<Path> temporary = new ArrayList<>();
    private final Map<String, Integer> sampled = new HashMap<>();
    private final Map<String, byte[]> iconBytesCache = new HashMap<>();
    private long nestedRemaining = 512L << 20;
    private int skipped;

    public record JarAssets(
            Map<String, String> names,
            Map<String, String> dimensions,
            Map<String, String> entities,
            Map<String, String> components,
            Map<String, byte[]> icons,
            Map<String, Integer> colors,
            int blockDefinitions,
            int skipped
    ) {}

    public record Palette(String fingerprint, int definitions, int skipped, Map<String, Integer> colors) {
        public Palette {
            colors = Map.copyOf(colors);
        }
    }

    private MaterialScanner() {}

    public static final String FILE = "terrain-palette.json";

    /** This is the only entry point used by the running server. Never discover or open mod jars here. */
    public static Palette read(Path file) throws IOException {
        if (Files.size(file) > 8L << 20) throw new IOException("Palette exceeds 8 MiB");
        try (var input = Files.newBufferedReader(file)) {
            Palette value = GSON.fromJson(input, Palette.class);
            if (value == null || value.fingerprint() == null || value.definitions() < value.colors().size()
                    || value.colors().values().stream().anyMatch(rgb -> rgb < 0 || rgb > 0xffffff))
                throw new IOException("Invalid terrain palette");
            return value;
        } catch (RuntimeException e) {
            throw new IOException("Invalid terrain palette", e);
        }
    }

    /** CLI only. Reuse per-archive results; never load the whole modpack into memory. */
    public static Palette generate(Path source, Path output, int delayMillis) throws IOException {
        if (delayMillis < 0 || delayMillis > 1000) throw new IllegalArgumentException("Invalid delay (0..1000 ms)");
        if (!output.getFileName().toString().endsWith(".json"))
            throw new IllegalArgumentException("Choose a dedicated .json output file");
        List<Path> jars;
        if (Files.isDirectory(source)) {
            try (var files = Files.list(source)) {
                jars = files.filter(p -> p.getFileName().toString().endsWith(".jar") && Files.isRegularFile(p))
                        .sorted().toList();
            }
        } else {
            jars = List.of(source);
        }
        if (jars.isEmpty()) throw new IOException("No mod archives found");
        Path directory = output.toAbsolutePath().getParent().resolve(".palette-cache");
        var colors = new TreeMap<String, Integer>();
        List<String> hashes = new ArrayList<>();
        int total = 0, skipped = 0;
        for (Path jar : jars) {
            String key = fingerprint(List.of(jar));
            hashes.add(key);
            Path cache = directory.resolve(key + ".json");
            Palette result = null;
            if (Files.isRegularFile(cache)) {
                try {
                    Palette cached = read(cache);
                    if (key.equals(cached.fingerprint())) result = cached;
                } catch (IOException e) {
                    LOG.warn("Rebuilding unreadable palette: {}", cache);
                }
            }
            if (result == null) {
                try (var scan = new MaterialScanner()) {
                    scan.index(jar, 0);
                    result = scan.build(key, delayMillis);
                }
                if (result.skipped() == 0) write(cache, result);
            }
            total += result.definitions();
            skipped += result.skipped();
            colors.putAll(result.colors());
        }
        if (colors.isEmpty()) throw new IOException("No static colors found; keeping previous palette");
        if (skipped != 0) throw new IOException("Incomplete scan: " + skipped + " unreadable or oversized archives");
        Palette result = new Palette(String.join(".", hashes), total, skipped, colors);
        write(output, result);
        return result;
    }

    private static void write(Path target, Palette value) throws IOException {
        Path folder = target.toAbsolutePath().getParent();
        Files.createDirectories(folder);
        Path tmp = Files.createTempFile(folder, "palette-", ".tmp");
        try {
            Files.writeString(tmp, GSON.toJson(value));
            read(tmp);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static String fingerprint(List<Path> jars) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update((byte) 1); // cache format and sampling algorithm
            for (Path jar : jars) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                digest.update(jar.getFileName().toString().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                try (var stream = new DigestInputStream(Files.newInputStream(jar), digest)) {
                    stream.transferTo(OutputStream.nullOutputStream());
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private void index(Path jar, int depth) {
        try {
            ZipFile zip = new ZipFile(jar.toFile());
            opened.add(zip);
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (name.startsWith("assets/") && (name.endsWith(".json") || name.endsWith(".png"))) {
                    assets.put(name, zip);
                } else if (depth < 3 && name.startsWith("META-INF/") && name.endsWith(".jar")) {
                    if (e.getSize() < 0 || e.getSize() > Math.min(nestedRemaining, 128L << 20)
                            || temporary.size() >= 256) {
                        skipped++;
                        continue;
                    }
                    nestedRemaining -= e.getSize();
                    Path nested = Files.createTempFile("forkworld-assets-", ".jar");
                    temporary.add(nested);
                    try (var in = zip.getInputStream(e); var out = Files.newOutputStream(nested)) {
                        byte[] buffer = new byte[65536];
                        long remaining = e.getSize();
                        while (remaining > 0) {
                            int n = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                            if (n < 0) throw new EOFException();
                            out.write(buffer, 0, n);
                            remaining -= n;
                        }
                    }
                    index(nested, depth + 1);
                }
            }
        } catch (IOException | RuntimeException badArchive) {
            skipped++;
            LOG.warn("Skipping mod archive {}: {}", jar.getFileName(), badArchive.toString());
        }
    }

    /** CLI only. The resulting local catalog is opened in the browser, never uploaded. */
    public static void itemCatalog(Path source, Path output, int delay) throws IOException {
        if (delay < 0 || delay > 1000 || !output.toString().endsWith(".json"))
            throw new IllegalArgumentException("Specify a .json output and 0..1000 ms delay");
        List<Path> jars;
        if (Files.isDirectory(source)) {
            try (var paths = Files.list(source)) {
                jars = paths.filter(p -> p.toString().endsWith(".jar") && Files.isRegularFile(p)).sorted().toList();
            }
        } else jars = List.of(source);
        Map<String,String> names = new TreeMap<>(), icons = new TreeMap<>();
        Map<String,String> dimensions = new TreeMap<>(), entities = new TreeMap<>(), components = new TreeMap<>();
        long available = 24L << 20;
        for (var jar : jars) {
            JarAssets scanned = scanJar(jar, delay, false);
            mergeTranslations(names, scanned.names());
            mergeTranslations(dimensions, scanned.dimensions());
            mergeTranslations(entities, scanned.entities());
            mergeTranslations(components, scanned.components());
            for (var e : scanned.icons().entrySet()) {
                if (available <= 0) break;
                byte[] png = e.getValue();
                if (png.length > 32768) continue;
                icons.put(e.getKey(), Base64.getEncoder().encodeToString(png));
                available -= png.length;
            }
            if (delay > 0) {
                try { Thread.sleep(delay); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
            }
        }
        if (names.isEmpty() && icons.isEmpty() && dimensions.isEmpty() && entities.isEmpty() && components.isEmpty())
            throw new IOException("No item or language assets found");
        try (var out = Files.newBufferedWriter(output, StandardOpenOption.CREATE_NEW)) {
            GSON.toJson(Map.of("names", names, "icons", icons, "dimensions", dimensions,
                    "entities", entities, "components", components), out);
        }
    }

    private static void mergeTranslations(Map<String, String> target, Map<String, String> src) {
        for (var e : src.entrySet()) {
            if (target.size() >= 60000 && !target.containsKey(e.getKey())) break;
            target.put(e.getKey(), e.getValue());
        }
    }

    /** Extract translations, model-aware icons, and optionally top-down block colors from a single JAR. */
    static JarAssets scanJar(Path jar, int delayMillis, boolean includeColors) throws IOException {
        Map<String, String> names = new TreeMap<>();
        Map<String, String> dimensions = new TreeMap<>();
        Map<String, String> entities = new TreeMap<>();
        Map<String, String> components = new TreeMap<>();
        Map<String, byte[]> icons = new TreeMap<>();
        Map<String, Integer> colors = new TreeMap<>();
        int blockDefs = 0;
        int skippedCount;
        try (var scan = new MaterialScanner()) {
            scan.index(jar, 0);
            scan.extractTranslations(names, dimensions, entities, components);
            scan.extractIcons(icons, delayMillis);
            if (includeColors) {
                Palette pal = scan.build("jar", delayMillis);
                colors.putAll(pal.colors());
                blockDefs = pal.definitions();
            }
            skippedCount = scan.skipped;
        }
        return new JarAssets(names, dimensions, entities, components, icons, colors, blockDefs, skippedCount);
    }

    private static boolean hasHan(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\u3400' && c <= '\u9fff') return true;
        }
        return false;
    }

    private void extractTranslations(Map<String, String> names, Map<String, String> dimensions,
                                     Map<String, String> entities, Map<String, String> components) {
        List<String> langPaths = assets.keySet().stream()
                .filter(p -> p.endsWith("/lang/zh_cn.json") || p.endsWith("/lang/en_us.json"))
                .sorted()
                .toList();
        for (String path : langPaths) {
            boolean isZh = path.endsWith("/lang/zh_cn.json");
            try {
                for (var pair : json(path).entrySet()) {
                    if (!pair.getValue().isJsonPrimitive()) continue;
                    String rawKey = pair.getKey();
                    int d1 = rawKey.indexOf('.');
                    if (d1 <= 0) continue;
                    int d2 = rawKey.indexOf('.', d1 + 1);
                    if (d2 <= d1 + 1 || d2 >= rawKey.length() - 1) continue;
                    String kind = rawKey.substring(0, d1);
                    String ns = rawKey.substring(d1 + 1, d2);
                    String sub = rawKey.substring(d2 + 1);
                    var labels = switch (kind) {
                        case "item", "block" -> names;
                        case "dimension", "planet" -> dimensions;
                        case "entity" -> entities;
                        case "component", "data_component_type" -> components;
                        default -> null;
                    };
                    if (labels == null) continue;
                    String text = pair.getValue().getAsString();
                    if (text.length() > 160 || labels.size() >= 60000) continue;
                    String key = ns + ":" + sub;
                    putLang(labels, key, text, isZh);
                    if ((labels == dimensions || labels == components) && sub.indexOf('.') >= 0) {
                        putLang(labels, ns + ":" + sub.replace('.', '/'), text, isZh);
                    }
                }
            } catch (IOException | RuntimeException bad) {
                LOG.warn("Skipping unreadable translations: {}", path);
            }
        }
    }

    private static void putLang(Map<String, String> labels, String key, String text, boolean isZh) {
        String prev = labels.get(key);
        if (isZh || prev == null || (hasHan(text) && !hasHan(prev))) {
            if (isZh || prev == null || !hasHan(prev)) {
                labels.put(key, text);
            }
        }
    }

    private void extractIcons(Map<String, byte[]> icons, int delayMillis) throws IOException {
        List<String> keys = new ArrayList<>(assets.keySet());
        Collections.sort(keys);
        int processed = 0;

        // Pass 1: MC 1.21.4+ / 26.3 client item definitions (assets/<ns>/items/<id>.json)
        for (String path : keys) {
            if (!path.endsWith(".json") || !path.contains("/items/")) continue;
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            String[] parts = path.split("/", 4);
            if (parts.length != 4 || !parts[2].equals("items") || parts[3].length() > 160) continue;
            String id = parts[1] + ":" + parts[3].substring(0, parts[3].length() - 5);
            if (icons.containsKey(id)) continue;
            throttle(++processed, delayMillis);
            try {
                JsonObject def = json(path);
                String modelId = extractModelId(def, 0);
                if (modelId == null) continue;
                String pngPath = resolveItemTexture(modelId);
                if (pngPath == null) continue;
                byte[] png = readIconPng(pngPath);
                if (png != null) icons.put(id, png);
            } catch (IOException | RuntimeException e) {
                LOG.debug("Cannot resolve item definition {}", id, e);
            }
        }

        // Pass 2: Legacy/direct item models (assets/<ns>/models/item/<id>.json)
        for (String path : keys) {
            if (!path.endsWith(".json") || !path.contains("/models/item/")) continue;
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            String[] parts = path.split("/", 5);
            if (parts.length != 5 || !parts[2].equals("models") || !parts[3].equals("item") || parts[4].length() > 160) continue;
            String sub = parts[4].substring(0, parts[4].length() - 5);
            String id = parts[1] + ":" + sub;
            if (icons.containsKey(id)) continue;
            throttle(++processed, delayMillis);
            try {
                String pngPath = resolveItemTexture(parts[1] + ":item/" + sub);
                if (pngPath == null) continue;
                byte[] png = readIconPng(pngPath);
                if (png != null) icons.put(id, png);
            } catch (IOException | RuntimeException e) {
                LOG.debug("Cannot resolve item model {}", id, e);
            }
        }

        // Pass 3: Direct texture name fallback (textures/item/*.png then textures/block/*.png)
        for (String folder : List.of("/textures/item/", "/textures/block/")) {
            for (String path : keys) {
                if (!path.endsWith(".png") || !path.contains(folder)) continue;
                String[] parts = path.split("/", 5);
                if (parts.length != 5 || parts[4].length() > 160) continue;
                String id = parts[1] + ":" + parts[4].substring(0, parts[4].length() - 4);
                if (icons.containsKey(id)) continue;
                byte[] png = readIconPng(path);
                if (png != null) icons.put(id, png);
            }
        }
    }

    private static void throttle(int count, int delayMillis) throws IOException {
        if (delayMillis > 0 && count % 32 == 0) {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }
    }

    private static String extractModelId(JsonElement element, int depth) {
        if (element == null || depth > 12) return null;
        if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
            return element.getAsString();
        }
        if (element.isJsonArray()) {
            for (JsonElement child : element.getAsJsonArray()) {
                String found = extractModelId(child, depth + 1);
                if (found != null) return found;
            }
            return null;
        }
        if (!element.isJsonObject()) return null;
        JsonObject obj = element.getAsJsonObject();
        if (obj.has("model")) {
            JsonElement m = obj.get("model");
            if (m.isJsonPrimitive() && m.getAsJsonPrimitive().isString()) {
                return m.getAsString();
            }
            String nested = extractModelId(m, depth + 1);
            if (nested != null) return nested;
        }
        for (String key : List.of("fallback", "on_true", "on_false", "base", "cases", "models", "entries")) {
            if (obj.has(key)) {
                String found = extractModelId(obj.get(key), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private String resolveItemTexture(String modelId) throws IOException {
        String id = modelId;
        Map<String, String> textures = new LinkedHashMap<>();
        Set<String> visited = new HashSet<>();
        while (visited.size() < 24 && visited.add(id)) {
            String path = asset("models", id, ".json");
            if (!assets.containsKey(path)) break;
            JsonObject model = json(path);
            if (model.has("textures") && model.get("textures").isJsonObject()) {
                for (var slot : model.getAsJsonObject("textures").entrySet()) {
                    var v = slot.getValue();
                    if (v.isJsonObject()) v = v.getAsJsonObject().get("sprite");
                    if (v != null && v.isJsonPrimitive()) textures.putIfAbsent(slot.getKey(), v.getAsString());
                }
            }
            if (!model.has("parent") || !model.get("parent").isJsonPrimitive()) break;
            id = model.get("parent").getAsString();
        }
        if (textures.isEmpty()) return null;
        List<String> candidates = new ArrayList<>();
        for (String slot : ITEM_SLOTS) {
            String v = textures.get(slot);
            if (v != null) candidates.add(v);
        }
        for (String v : textures.values()) {
            if (v != null && !v.startsWith("#")) candidates.add(v);
        }
        for (String candidate : candidates) {
            String ref = candidate;
            for (int i = 0; i < 24 && ref != null && ref.startsWith("#"); i++) {
                ref = textures.get(ref.substring(1));
            }
            if (ref == null || ref.startsWith("#")) continue;
            String png = asset("textures", ref, ".png");
            if (assets.containsKey(png)) return png;
        }
        return null;
    }

    private byte[] readIconPng(String path) throws IOException {
        if (iconBytesCache.containsKey(path)) return iconBytesCache.get(path);
        var zip = assets.get(path);
        if (zip == null) return null;
        var entry = zip.getEntry(path);
        if (entry == null || entry.getSize() < 24 || entry.getSize() > 131072) {
            iconBytesCache.put(path, null);
            return null;
        }
        byte[] result = null;
        try (var in = zip.getInputStream(entry)) {
            byte[] png = in.readNBytes(131073);
            if (png.length >= 24 && png.length <= 131072) {
                var header = java.nio.ByteBuffer.wrap(png);
                if (header.getLong(0) == 0x89504e470d0a1a0aL) {
                    int width = header.getInt(16);
                    int height = header.getInt(20);
                    if (width >= 1 && width <= 128 && height == width && png.length <= 65536) {
                        result = png;
                    } else if (width >= 1 && width <= 128 && height > width && height % width == 0 && height <= 4096) {
                        var img = ImageIO.read(new ByteArrayInputStream(png));
                        if (img != null && img.getWidth() == width && img.getHeight() >= width) {
                            var frame = img.getSubimage(0, 0, width, width);
                            var out = new ByteArrayOutputStream();
                            if (ImageIO.write(frame, "png", out) && out.size() <= 65536) {
                                result = out.toByteArray();
                            }
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.debug("Skipping unreadable icon {}", path, e);
        }
        iconBytesCache.put(path, result);
        return result;
    }

    private Palette build(String key, int delayMillis) throws IOException {
        int total = 0;
        Map<String, Integer> colors = new HashMap<>();
        for (String name : assets.keySet()) {
            if (!name.contains("/blockstates/") || !name.endsWith(".json")) continue;
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            String[] path = name.split("/", 4);
            if (path.length != 4 || !path[2].equals("blockstates") || path[1].equals("minecraft")) continue;
            if (++total % 16 == 0 && delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
            }
            String id = path[1] + ":" + path[3].substring(0, path[3].length() - 5);
            try {
                JsonObject block = json(name);
                Integer color = null;
                if (block.has("variants")) {
                    for (var v : block.getAsJsonObject("variants").entrySet()) {
                        color = variant(v.getValue());
                        if (color != null) break;
                    }
                } else if (block.has("multipart")) {
                    for (var part : block.getAsJsonArray("multipart")) {
                        color = variant(part.getAsJsonObject().get("apply"));
                        if (color != null) break;
                    }
                }
                if (color != null) colors.put(id, color);
            } catch (IOException | RuntimeException invalid) {
                LOG.debug("Cannot resolve block {}", id, invalid);
            }
        }
        return new Palette(key, total, skipped, colors);
    }

    private JsonObject json(String name) throws IOException {
        var zip = assets.get(name);
        if (zip == null) return new JsonObject();
        var entry = zip.getEntry(name);
        if (entry.getSize() > 1048576) throw new IOException("Oversized model");
        try (var in = zip.getInputStream(entry)) {
            return JsonParser.parseString(new String(in.readNBytes(1048576), StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private Integer variant(JsonElement value) throws IOException {
        if (value == null) return null;
        if (!value.isJsonArray()) return model(value.getAsJsonObject());
        long r = 0, g = 0, b = 0, sum = 0;
        for (var item : value.getAsJsonArray()) {
            JsonObject option = item.getAsJsonObject();
            Integer rgb = model(option);
            if (rgb == null) continue;
            long weight = option.has("weight") ? Math.max(1, option.get("weight").getAsInt()) : 1;
            r += (rgb >> 16) * weight;
            g += ((rgb >> 8) & 255) * weight;
            b += (rgb & 255) * weight;
            sum += weight;
        }
        return average(r, g, b, sum);
    }

    private static String asset(String type, String id, String suffix) {
        int colon = id.indexOf(':');
        return "assets/" + (colon < 0 ? "minecraft" : id.substring(0, colon))
                + "/" + type + "/" + id.substring(colon + 1) + suffix;
    }

    private Integer model(JsonObject option) throws IOException {
        if (!option.has("model")) return null;
        String id = option.get("model").getAsString();
        Map<String, String> textures = new HashMap<>();
        List<String> faces = new ArrayList<>();
        boolean elementsFound = false;
        Set<String> parents = new HashSet<>();
        while (parents.size() < 24 && parents.add(id)) {
            JsonObject model = json(asset("models", id, ".json"));
            if (model.has("textures")) {
                for (var slot : model.getAsJsonObject("textures").entrySet()) {
                    var v = slot.getValue();
                    if (v.isJsonObject()) v = v.getAsJsonObject().get("sprite");
                    if (v != null && v.isJsonPrimitive()) textures.putIfAbsent(slot.getKey(), v.getAsString());
                }
            }
            if (!elementsFound && model.has("elements")) {
                elementsFound = true;
                for (var element : model.getAsJsonArray("elements")) {
                    var sides = element.getAsJsonObject().getAsJsonObject("faces");
                    if (sides != null && sides.has("up"))
                        faces.add(sides.getAsJsonObject("up").get("texture").getAsString());
                }
            }
            if (!model.has("parent")) break;
            id = model.get("parent").getAsString();
        }
        for (String slot : SLOTS) faces.add("#" + slot);
        for (String face : faces) {
            String ref = face;
            for (int i = 0; i < 24 && ref != null && ref.startsWith("#"); i++)
                ref = textures.get(ref.substring(1));
            if (ref == null || ref.startsWith("#")) continue;
            String png = asset("textures", ref, ".png");
            if (!assets.containsKey(png)) continue;
            if (!sampled.containsKey(png)) sampled.put(png, sample(png));
            Integer color = sampled.get(png);
            if (color != null) return color;
        }
        return null;
    }

    // Alpha-weighted representative color, including every pixel of animation strips.
    private Integer sample(String name) throws IOException {
        var zip = assets.get(name);
        var entry = zip.getEntry(name);
        if (entry.getSize() > 8388608) return null;
        var reader = ImageIO.getImageReadersByFormatName("png").next();
        try (var raw = zip.getInputStream(entry); var input = new MemoryCacheImageInputStream(raw)) {
            reader.setInput(input, true, true);
            int w = reader.getWidth(0), h = reader.getHeight(0);
            if ((long) w * h > 4194304) return null;
            var image = reader.read(0);
            long r = 0, g = 0, b = 0, sum = 0;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int argb = image.getRGB(x, y);
                    int alpha = argb >>> 24;
                    r += ((argb >> 16) & 255) * alpha;
                    g += ((argb >> 8) & 255) * alpha;
                    b += (argb & 255) * alpha;
                    sum += alpha;
                }
            }
            return average(r, g, b, sum);
        } finally {
            reader.dispose();
        }
    }

    private static Integer average(long r, long g, long b, long sum) {
        if (sum == 0) return null;
        return (int) (((r + sum/2) / sum << 16) | ((g + sum/2) / sum << 8) | ((b + sum/2) / sum));
    }

    @Override public void close() {
        for (var zip : opened) {
            try { zip.close(); } catch (IOException e) { LOG.debug("Archive close failed", e); }
        }
        for (Path file : temporary) {
            try { Files.deleteIfExists(file); } catch (IOException e) { LOG.warn("Cannot delete {}", file, e); }
        }
    }
}
