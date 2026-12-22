package com.forkworld.core.scanner;

import com.forkworld.core.anvil.AnvilRegionReader;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Discovers Minecraft world files recursively without hard-coding MC 1.21 vs 26.3 layouts.
 * Automatically classifies Anvil .mca files (anywhere under dimensions/ or legacy region/DIM-*),
 * skips companion .mcc external chunk files owned by .mca directories, and preserves every other
 * file verbatim (level.dat, players/**, data/**, streamsreflowing/**, unknown mod files, etc.).
 */
public final class WorldLayoutScanner {
    private static final Pattern EXTERNAL_CHUNK_PATTERN = Pattern.compile("^c\\.(-?\\d+)\\.(-?\\d+)\\.mcc$");

    private WorldLayoutScanner() {
    }

    public record ScannedFile(String relPath, Path absPath, long size, long mtimeMillis) {
    }

    public record ScanResult(List<ScannedFile> mcaFiles, List<ScannedFile> regularFiles) {
    }

    public static ScanResult scan(Path worldDir, Path... excludedPaths) throws IOException {
        Path normalizedRoot = worldDir.toAbsolutePath().normalize();
        Set<Path> excluded = new HashSet<>();
        if (excludedPaths != null) {
            for (Path p : excludedPaths) {
                if (p != null) {
                    excluded.add(p.toAbsolutePath().normalize());
                }
            }
        }

        List<ScannedFile> mcaFiles = new ArrayList<>();
        List<ScannedFile> candidateRegular = new ArrayList<>();
        Set<Path> mcaParentDirs = new HashSet<>();

        Files.walkFileTree(normalizedRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (excluded.contains(dir.toAbsolutePath().normalize())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                String name = dir.getFileName() != null ? dir.getFileName().toString() : "";
                if (name.equals("forkworld") && dir.getParent() != null && dir.getParent().equals(normalizedRoot)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                Path normFile = file.toAbsolutePath().normalize();
                if (excluded.contains(normFile)) {
                    return FileVisitResult.CONTINUE;
                }
                String name = normFile.getFileName().toString();
                if (name.equals("session.lock") || name.endsWith(".tmp") || name.endsWith(".lock")) {
                    return FileVisitResult.CONTINUE;
                }
                // Skip SQLite WAL/SHM companions if repo happens to sit adjacent
                if (name.endsWith(".db-wal") || name.endsWith(".db-shm")) {
                    return FileVisitResult.CONTINUE;
                }
                String relPath = toUnixRelative(normalizedRoot, normFile);
                long mtime = attrs.lastModifiedTime().toMillis();
                long size = attrs.size();
                ScannedFile scanned = new ScannedFile(relPath, normFile, size, mtime);
                if (AnvilRegionReader.isRegionFileName(name)) {
                    mcaFiles.add(scanned);
                    mcaParentDirs.add(normFile.getParent());
                } else {
                    candidateRegular.add(scanned);
                }
                return FileVisitResult.CONTINUE;
            }
        });

        List<ScannedFile> regularFiles = new ArrayList<>(candidateRegular.size());
        for (ScannedFile f : candidateRegular) {
            String name = f.absPath().getFileName().toString();
            if (EXTERNAL_CHUNK_PATTERN.matcher(name).matches() && mcaParentDirs.contains(f.absPath().getParent())) {
                // Owned by AnvilRegionReader / AnvilRegionWriter
                continue;
            }
            regularFiles.add(f);
        }

        mcaFiles.sort((a, b) -> a.relPath().compareTo(b.relPath()));
        regularFiles.sort((a, b) -> a.relPath().compareTo(b.relPath()));
        return new ScanResult(mcaFiles, regularFiles);
    }

    public static String toUnixRelative(Path root, Path target) {
        return root.relativize(target).toString().replace('\\', '/');
    }

    /**
     * Extracts a human-friendly dimension label from a region or file relative path.
     * Supports both MC 26.3 ("dimensions/<ns>/<path>/...") and legacy 1.21 ("region/", "DIM-1/", "DIM1/").
     */
    public static String extractDimensionLabel(String relPath) {
        if (relPath.startsWith("dimensions/")) {
            String[] parts = relPath.split("/");
            if (parts.length >= 3) {
                return parts[1] + ":" + parts[2];
            }
        }
        if (relPath.startsWith("DIM-1/")) {
            return "minecraft:the_nether";
        }
        if (relPath.startsWith("DIM1/")) {
            return "minecraft:the_end";
        }
        if (relPath.startsWith("region/") || relPath.startsWith("entities/") || relPath.startsWith("poi/")) {
            return "minecraft:overworld";
        }
        return "global";
    }

    /**
     * Extracts the region storage type ("region", "entities", "poi") from a region relative path.
     */
    public static String extractRegionType(String relPath) {
        String[] parts = relPath.split("/");
        if (parts.length >= 2) {
            return parts[parts.length - 2];
        }
        return "region";
    }

    /**
     * Formats an MC 26.3 region relative path for a given dimension, region type, and chunk coordinates.
     */
    public static String formatMc263RegionPath(String dimension, String regionType, int chunkX, int chunkZ) {
        String[] parts = dimension.split(":", 2);
        String ns = parts.length == 2 ? parts[0] : "minecraft";
        String path = parts.length == 2 ? parts[1] : parts[0];
        int rx = chunkX >> 5;
        int rz = chunkZ >> 5;
        return "dimensions/" + ns + "/" + path + "/" + regionType + "/r." + rx + "." + rz + ".mca";
    }
}
