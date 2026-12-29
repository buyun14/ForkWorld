package com.forkworld.core.render;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Incremental per-JAR asset cache (names, dimensions, entities, components, PNG icons,
 * and terrain block colors). Never loads mod classes and serves icons via O(1) ZipFile seek.
 */
public final class ModAssetCache implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ModAssetCache.class);
    private static final Gson GSON = new Gson();
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9_.-]+:[a-z0-9_./-]+$");
    private static final int FORMAT_VERSION = 2;
    private static final long MAX_CUSTOM_JSON_BYTES = 32L * 1024 * 1024;
    private static final byte[] EMPTY_NAMES = "{\"revision\":\"\",\"names\":{},\"dimensions\":{},\"entities\":{},\"components\":{},\"iconIds\":[]}"
            .getBytes(StandardCharsets.UTF_8);

    public record Status(
            boolean enabled,
            boolean stale,
            String revision,
            long scannedAtMillis,
            int jarCount,
            int nameCount,
            int dimensionCount,
            int entityCount,
            int componentCount,
            int iconCount,
            int colorCount,
            int customNameCount,
            int customIconCount
    ) {}

    public record ScanResult(
            String revision,
            int jarCount,
            int rescannedJars,
            int nameCount,
            int dimensionCount,
            int entityCount,
            int componentCount,
            int iconCount,
            int colorCount,
            long durationMillis
    ) {}

    private record JarMeta(long size, long modifiedMillis, String sha256) {}

    private record JarTextData(
            Map<String, String> names,
            Map<String, String> dimensions,
            Map<String, String> entities,
            Map<String, String> components,
            Map<String, Integer> colors
    ) {}

    private record CustomTextData(
            Map<String, String> names,
            Map<String, String> dimensions,
            Map<String, String> entities,
            Map<String, String> components
    ) {}

    private record Manifest(
            String modsFingerprint,
            String revision,
            long scannedAtMillis,
            int jarCount,
            int nameCount,
            int dimensionCount,
            int entityCount,
            int componentCount,
            int iconCount,
            int colorCount,
            int customNameCount,
            int customIconCount
    ) {}

    private final Path cacheDir;
    private final Path jarsDir;
    private final Path paletteOut;
    private final Path modsDir;
    private final Path namesFile;
    private final Path iconsFile;
    private final Path customNamesFile;
    private final Path customIconsFile;
    private final Path manifestFile;
    private final Path jarIndexFile;

    private ZipFile openIcons;
    private ZipFile openCustomIcons;
    private Manifest cachedManifest;

    public ModAssetCache(Path cacheDir, Path paletteOut, Path modsDir) {
        this.cacheDir = cacheDir.toAbsolutePath().normalize();
        this.jarsDir = this.cacheDir.resolve("jars");
        this.paletteOut = paletteOut == null ? null : paletteOut.toAbsolutePath().normalize();
        this.modsDir = modsDir == null ? null : modsDir.toAbsolutePath().normalize();
        this.namesFile = this.cacheDir.resolve("names.json");
        this.iconsFile = this.cacheDir.resolve("icons.zip");
        this.customNamesFile = this.cacheDir.resolve("custom-names.json");
        this.customIconsFile = this.cacheDir.resolve("custom-icons.zip");
        this.manifestFile = this.cacheDir.resolve("manifest.json");
        this.jarIndexFile = this.cacheDir.resolve("jar-index.json");
    }

    public boolean isEnabled() {
        return modsDir != null && Files.isDirectory(modsDir);
    }

    public synchronized Status status() {
        Manifest m = loadManifest();
        boolean enabled = isEnabled();
        String currentFp = enabled ? computeModsFingerprint(listModJars()) : "";
        boolean stale = enabled && (m == null || !Objects.equals(m.modsFingerprint(), currentFp));
        if (m == null) {
            return new Status(enabled, stale, "", 0L, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }
        return new Status(enabled, stale, m.revision(), m.scannedAtMillis(), m.jarCount(),
                m.nameCount(), m.dimensionCount(), m.entityCount(), m.componentCount(),
                m.iconCount(), m.colorCount(), m.customNameCount(), m.customIconCount());
    }

    public synchronized ScanResult scan(int delayMillis, boolean forceFull) throws IOException {
        if (!isEnabled()) throw new IllegalArgumentException("未配置 mods 目录，无法扫描模组资源");
        if (delayMillis < 0 || delayMillis > 1000) throw new IllegalArgumentException("Invalid delay (0..1000 ms)");
        long started = System.currentTimeMillis();
        Files.createDirectories(jarsDir);

        List<Path> jars = listModJars();
        String modsFp = computeModsFingerprint(jars);
        Map<String, JarMeta> oldIndex = loadJarIndex();
        Map<String, JarMeta> newIndex = new LinkedHashMap<>();
        Set<String> activeHashes = new HashSet<>();
        int rescanned = 0;

        for (Path jar : jars) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            String fileName = jar.getFileName().toString();
            long size = Files.size(jar);
            long mtime = Files.getLastModifiedTime(jar).toMillis();
            JarMeta prev = oldIndex.get(fileName);
            String sha;
            if (!forceFull && prev != null && prev.size() == size && prev.modifiedMillis() == mtime
                    && Files.isRegularFile(jarJson(prev.sha256()))
                    && Files.isRegularFile(jarIconsZip(prev.sha256()))) {
                sha = prev.sha256();
            } else {
                sha = sha256File(jar);
                if (forceFull || !Files.isRegularFile(jarJson(sha)) || !Files.isRegularFile(jarIconsZip(sha))) {
                    MaterialScanner.JarAssets extracted = MaterialScanner.scanJar(jar, delayMillis, true);
                    writeAtomic(jarJson(sha), GSON.toJson(new JarTextData(
                            extracted.names(), extracted.dimensions(), extracted.entities(),
                            extracted.components(), extracted.colors())).getBytes(StandardCharsets.UTF_8));
                    writeIconsZip(jarIconsZip(sha), extracted.icons());
                    rescanned++;
                }
            }
            activeHashes.add(sha);
            newIndex.put(fileName, new JarMeta(size, mtime, sha));
        }

        writeAtomic(jarIndexFile, GSON.toJson(newIndex).getBytes(StandardCharsets.UTF_8));
        Manifest merged = rebuildMerged(modsFp, newIndex, true);
        pruneOrphanJarCaches(activeHashes);

        return new ScanResult(
                merged.revision(), merged.jarCount(), rescanned,
                merged.nameCount(), merged.dimensionCount(), merged.entityCount(),
                merged.componentCount(), merged.iconCount(), merged.colorCount(),
                System.currentTimeMillis() - started
        );
    }

    public synchronized byte[] readNamesJson() throws IOException {
        if (!Files.isRegularFile(namesFile)) return EMPTY_NAMES;
        return Files.readAllBytes(namesFile);
    }

    public synchronized byte[] readIconPng(String itemId) throws IOException {
        if (itemId == null || itemId.length() > 256 || itemId.contains("..")
                || !ID_PATTERN.matcher(itemId).matches()) {
            throw new IllegalArgumentException("无效的资源 ID");
        }
        String entryName = idToEntry(itemId);
        // Custom uploaded overrides take precedence over scanned mod icons.
        byte[] custom = readZipEntry(ensureCustomIconsOpen(), entryName);
        if (custom != null) return custom;
        return readZipEntry(ensureIconsOpen(), entryName);
    }

    public synchronized Status importCustomCatalog(byte[] jsonBytes) throws IOException {
        if (jsonBytes == null || jsonBytes.length == 0 || jsonBytes.length > MAX_CUSTOM_JSON_BYTES) {
            throw new IllegalArgumentException("补充图鉴大小无效（上限 32 MiB）");
        }
        String text = new String(jsonBytes, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        JsonObject root;
        try {
            root = JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("补充图鉴不是有效的 JSON 对象");
        }
        Files.createDirectories(cacheDir);
        CustomTextData prev = loadCustomText();
        Map<String, String> names = new TreeMap<>(prev.names());
        Map<String, String> dims = new TreeMap<>(prev.dimensions());
        Map<String, String> entities = new TreeMap<>(prev.entities());
        Map<String, String> components = new TreeMap<>(prev.components());

        ingestField(root.get("names"), names);
        ingestField(root.get("dimensions"), dims);
        ingestField(root.get("entities"), entities);
        ingestField(root.get("components"), components);

        // Also accept raw MC zh_cn.json / en_us.json flat keys
        for (var entry : root.entrySet()) {
            if (!entry.getValue().isJsonPrimitive()) continue;
            String rawKey = entry.getKey();
            int d1 = rawKey.indexOf('.');
            if (d1 <= 0) continue;
            int d2 = rawKey.indexOf('.', d1 + 1);
            if (d2 <= d1 + 1 || d2 >= rawKey.length() - 1) continue;
            String kind = rawKey.substring(0, d1);
            String ns = rawKey.substring(d1 + 1, d2);
            String sub = rawKey.substring(d2 + 1);
            Map<String, String> target = switch (kind) {
                case "item", "block" -> names;
                case "dimension", "planet" -> dims;
                case "entity" -> entities;
                case "component", "data_component_type" -> components;
                default -> null;
            };
            if (target == null) continue;
            String val = sanitizeLabel(entry.getValue().getAsString());
            if (val == null) continue;
            String id = ns + ":" + sub;
            if (ID_PATTERN.matcher(id).matches() && target.size() < 100000) {
                target.put(id, val);
                if ((target == dims || target == components) && sub.indexOf('.') >= 0) {
                    target.put(ns + ":" + sub.replace('.', '/'), val);
                }
            }
        }

        // Merge icons into custom-icons.zip
        Map<String, byte[]> mergedCustomIcons = readAllZipEntries(customIconsFile);
        int addedIcons = 0;
        if (root.has("icons") && root.get("icons").isJsonObject()) {
            for (var e : root.getAsJsonObject("icons").entrySet()) {
                String id = e.getKey();
                if (!ID_PATTERN.matcher(id).matches() || id.contains("..") || !e.getValue().isJsonPrimitive()) continue;
                String b64 = e.getValue().getAsString();
                if (b64.length() > 90000 || !b64.startsWith("iVBORw0KGgo")) continue;
                try {
                    byte[] png = Base64.getDecoder().decode(b64);
                    if (png.length >= 24 && png.length <= 65536) {
                        mergedCustomIcons.put(idToEntry(id), png);
                        addedIcons++;
                    }
                } catch (IllegalArgumentException ignored) {
                    // skip invalid base64 icon
                }
            }
        }

        if (names.isEmpty() && dims.isEmpty() && entities.isEmpty() && components.isEmpty() && addedIcons == 0 && mergedCustomIcons.isEmpty()) {
            throw new IllegalArgumentException("未在上传文件中找到可用的名称或图标");
        }

        closeZip(openCustomIcons);
        openCustomIcons = null;
        writeAtomic(customNamesFile, GSON.toJson(new CustomTextData(names, dims, entities, components))
                .getBytes(StandardCharsets.UTF_8));
        if (!mergedCustomIcons.isEmpty()) {
            writeRawZip(customIconsFile, mergedCustomIcons);
        }

        Manifest existing = loadManifest();
        String fp = existing != null ? existing.modsFingerprint() : "";
        rebuildMerged(fp, loadJarIndex(), false);
        return status();
    }

    public synchronized Status clearCustomCatalog() throws IOException {
        closeZip(openCustomIcons);
        openCustomIcons = null;
        Files.deleteIfExists(customNamesFile);
        Files.deleteIfExists(customIconsFile);
        Manifest existing = loadManifest();
        String fp = existing != null ? existing.modsFingerprint() : "";
        rebuildMerged(fp, loadJarIndex(), false);
        return status();
    }

    private Manifest rebuildMerged(String modsFp, Map<String, JarMeta> jarIndex, boolean writePalette) throws IOException {
        Files.createDirectories(cacheDir);
        Map<String, String> names = new TreeMap<>();
        Map<String, String> dims = new TreeMap<>();
        Map<String, String> entities = new TreeMap<>();
        Map<String, String> components = new TreeMap<>();
        Map<String, Integer> colors = new TreeMap<>();
        Map<String, byte[]> iconEntries = new TreeMap<>();

        List<String> jarHashes = new ArrayList<>();
        for (JarMeta meta : jarIndex.values()) {
            String sha = meta.sha256();
            jarHashes.add(sha);
            Path jFile = jarJson(sha);
            if (Files.isRegularFile(jFile)) {
                try {
                    JarTextData data = GSON.fromJson(Files.readString(jFile, StandardCharsets.UTF_8), JarTextData.class);
                    if (data != null) {
                        mergePrefZh(names, data.names());
                        mergePrefZh(dims, data.dimensions());
                        mergePrefZh(entities, data.entities());
                        mergePrefZh(components, data.components());
                        if (data.colors() != null) colors.putAll(data.colors());
                    }
                } catch (RuntimeException | IOException e) {
                    LOG.warn("Ignoring corrupt asset cache {}", jFile, e);
                }
            }
            Path zFile = jarIconsZip(sha);
            if (Files.isRegularFile(zFile)) {
                iconEntries.putAll(readAllZipEntries(zFile));
            }
        }

        // Apply custom overlay on top
        CustomTextData custom = loadCustomText();
        int customNameCount = custom.names().size() + custom.dimensions().size()
                + custom.entities().size() + custom.components().size();
        mergePrefZh(names, custom.names());
        mergePrefZh(dims, custom.dimensions());
        mergePrefZh(entities, custom.entities());
        mergePrefZh(components, custom.components());

        Map<String, byte[]> customIcons = readAllZipEntries(customIconsFile);
        Set<String> allIconIds = new TreeSet<>();
        for (String entry : iconEntries.keySet()) allIconIds.add(entryToId(entry));
        for (String entry : customIcons.keySet()) allIconIds.add(entryToId(entry));

        closeZip(openIcons);
        openIcons = null;
        closeZip(openCustomIcons);
        openCustomIcons = null;
        writeRawZip(iconsFile, iconEntries);

        String revision = shortRevision(modsFp, customNameCount, customIcons.size(), names.size(), allIconIds.size());
        Map<String, Object> namesPayload = new LinkedHashMap<>();
        namesPayload.put("revision", revision);
        namesPayload.put("names", names);
        namesPayload.put("dimensions", dims);
        namesPayload.put("entities", entities);
        namesPayload.put("components", components);
        namesPayload.put("iconIds", allIconIds);
        writeAtomic(namesFile, GSON.toJson(namesPayload).getBytes(StandardCharsets.UTF_8));

        if (writePalette && paletteOut != null && !colors.isEmpty()) {
            MaterialScanner.Palette palette = new MaterialScanner.Palette(
                    String.join(".", jarHashes), colors.size(), 0, colors);
            writeAtomic(paletteOut, GSON.toJson(palette).getBytes(StandardCharsets.UTF_8));
        }

        Manifest manifest = new Manifest(
                modsFp, revision, System.currentTimeMillis(),
                jarIndex.size(), names.size(), dims.size(), entities.size(),
                components.size(), allIconIds.size(), colors.size(),
                customNameCount, customIcons.size()
        );
        writeAtomic(manifestFile, GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
        this.cachedManifest = manifest;
        return manifest;
    }

    private void pruneOrphanJarCaches(Set<String> activeHashes) {
        if (!Files.isDirectory(jarsDir)) return;
        try (var stream = Files.list(jarsDir)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                int dot = name.indexOf('.');
                if (dot <= 0) continue;
                String hash = name.substring(0, dot);
                if (!activeHashes.contains(hash)) {
                    Files.deleteIfExists(p);
                }
            }
        } catch (IOException e) {
            LOG.debug("Failed to prune old jar asset caches", e);
        }
    }

    private List<Path> listModJars() {
        if (modsDir == null || !Files.isDirectory(modsDir)) return List.of();
        try (var stream = Files.list(modsDir)) {
            return stream
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static String computeModsFingerprint(List<Path> jars) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((byte) FORMAT_VERSION);
            for (Path jar : jars) {
                md.update(jar.getFileName().toString().getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(Long.toString(Files.size(jar)).getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(Long.toString(Files.getLastModifiedTime(jar).toMillis()).getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (IOException | NoSuchAlgorithmException e) {
            return "";
        }
    }

    private static String shortRevision(String modsFp, int customNames, int customIcons, int names, int icons) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((modsFp + "|" + customNames + "|" + customIcons + "|" + names + "|" + icons)
                    .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest(), 0, 8);
        } catch (NoSuchAlgorithmException e) {
            return Long.toHexString(System.currentTimeMillis());
        }
    }

    private static String sha256File(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((byte) FORMAT_VERSION);
            md.update(file.getFileName().toString().getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            try (var in = new DigestInputStream(Files.newInputStream(file), md)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private Path jarJson(String sha) {
        return jarsDir.resolve(sha + ".json");
    }

    private Path jarIconsZip(String sha) {
        return jarsDir.resolve(sha + ".icons.zip");
    }

    private Manifest loadManifest() {
        if (cachedManifest != null) return cachedManifest;
        if (!Files.isRegularFile(manifestFile)) return null;
        try {
            cachedManifest = GSON.fromJson(Files.readString(manifestFile, StandardCharsets.UTF_8), Manifest.class);
            return cachedManifest;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private Map<String, JarMeta> loadJarIndex() {
        if (!Files.isRegularFile(jarIndexFile)) return new LinkedHashMap<>();
        try {
            var type = new com.google.gson.reflect.TypeToken<LinkedHashMap<String, JarMeta>>() {}.getType();
            Map<String, JarMeta> loaded = GSON.fromJson(Files.readString(jarIndexFile, StandardCharsets.UTF_8), type);
            return loaded == null ? new LinkedHashMap<>() : loaded;
        } catch (IOException | RuntimeException e) {
            return new LinkedHashMap<>();
        }
    }

    private CustomTextData loadCustomText() {
        if (!Files.isRegularFile(customNamesFile)) {
            return new CustomTextData(Map.of(), Map.of(), Map.of(), Map.of());
        }
        try {
            CustomTextData data = GSON.fromJson(Files.readString(customNamesFile, StandardCharsets.UTF_8), CustomTextData.class);
            if (data == null) return new CustomTextData(Map.of(), Map.of(), Map.of(), Map.of());
            return new CustomTextData(
                    data.names() == null ? Map.of() : data.names(),
                    data.dimensions() == null ? Map.of() : data.dimensions(),
                    data.entities() == null ? Map.of() : data.entities(),
                    data.components() == null ? Map.of() : data.components()
            );
        } catch (IOException | RuntimeException e) {
            return new CustomTextData(Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    private ZipFile ensureIconsOpen() throws IOException {
        if (openIcons == null && Files.isRegularFile(iconsFile)) {
            openIcons = new ZipFile(iconsFile.toFile());
        }
        return openIcons;
    }

    private ZipFile ensureCustomIconsOpen() throws IOException {
        if (openCustomIcons == null && Files.isRegularFile(customIconsFile)) {
            openCustomIcons = new ZipFile(customIconsFile.toFile());
        }
        return openCustomIcons;
    }

    private static byte[] readZipEntry(ZipFile zip, String entryName) throws IOException {
        if (zip == null) return null;
        ZipEntry entry = zip.getEntry(entryName);
        if (entry == null) return null;
        try (InputStream in = zip.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }

    private static Map<String, byte[]> readAllZipEntries(Path zipPath) {
        Map<String, byte[]> out = new TreeMap<>();
        if (!Files.isRegularFile(zipPath)) return out;
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.isDirectory()) continue;
                try (InputStream in = zip.getInputStream(e)) {
                    out.put(e.getName(), in.readAllBytes());
                }
            }
        } catch (IOException e) {
            LOG.warn("Ignoring unreadable icon archive {}", zipPath, e);
        }
        return out;
    }

    private static void writeIconsZip(Path target, Map<String, byte[]> iconsById) throws IOException {
        Map<String, byte[]> byEntry = new TreeMap<>();
        for (var e : iconsById.entrySet()) {
            byEntry.put(idToEntry(e.getKey()), e.getValue());
        }
        writeRawZip(target, byEntry);
    }

    private static void writeRawZip(Path target, Map<String, byte[]> entries) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, "icons-", ".tmp");
        try {
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(tmp))) {
                for (var e : entries.entrySet()) {
                    byte[] data = e.getValue();
                    ZipEntry ze = new ZipEntry(e.getKey());
                    // Store pre-compressed PNG bytes directly for O(1) seek serving.
                    ze.setMethod(ZipEntry.STORED);
                    ze.setSize(data.length);
                    ze.setCompressedSize(data.length);
                    CRC32 crc = new CRC32();
                    crc.update(data);
                    ze.setCrc(crc.getValue());
                    zos.putNextEntry(ze);
                    zos.write(data);
                    zos.closeEntry();
                }
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, "asset-", ".tmp");
        try {
            Files.write(tmp, bytes);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void ingestField(JsonElement el, Map<String, String> target) {
        if (el == null || !el.isJsonObject()) return;
        for (var entry : el.getAsJsonObject().entrySet()) {
            if (!entry.getValue().isJsonPrimitive()) continue;
            String id = entry.getKey();
            if (!ID_PATTERN.matcher(id).matches() || id.length() > 256) continue;
            String val = sanitizeLabel(entry.getValue().getAsString());
            if (val != null && target.size() < 100000) {
                target.put(id, val);
            }
        }
    }

    private static String sanitizeLabel(String raw) {
        if (raw == null) return null;
        String clean = raw.replaceAll("§[0-9a-fklmnorA-FKLMNOR]", "").trim();
        if (clean.isEmpty() || clean.length() > 160) return null;
        return clean;
    }

    private static boolean hasHan(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\u3400' && c <= '\u9fff') return true;
        }
        return false;
    }

    private static void mergePrefZh(Map<String, String> target, Map<String, String> src) {
        if (src == null) return;
        for (var e : src.entrySet()) {
            String prev = target.get(e.getKey());
            String next = e.getValue();
            if (prev == null || hasHan(next) || !hasHan(prev)) {
                target.put(e.getKey(), next);
            }
        }
    }

    private static String idToEntry(String id) {
        int colon = id.indexOf(':');
        return id.substring(0, colon) + "/" + id.substring(colon + 1) + ".png";
    }

    private static String entryToId(String entry) {
        int slash = entry.indexOf('/');
        String ns = entry.substring(0, slash);
        String path = entry.substring(slash + 1, entry.length() - 4);
        return ns + ":" + path;
    }

    private static void closeZip(ZipFile z) {
        if (z != null) {
            try { z.close(); } catch (IOException ignored) {}
        }
    }

    @Override
    public synchronized void close() {
        closeZip(openIcons);
        openIcons = null;
        closeZip(openCustomIcons);
        openCustomIcons = null;
    }
}
