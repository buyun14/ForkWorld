package com.forkworld.cli;

import com.forkworld.core.engine.ForkWorldRepository;
import com.forkworld.core.render.MaterialScanner;
import com.forkworld.core.model.BackupOptions;
import com.forkworld.core.model.BackupResult;
import com.forkworld.core.model.BranchInfo;
import com.forkworld.core.model.DiffResult;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.model.GcStats;
import com.forkworld.core.model.RepositoryStats;
import com.forkworld.core.model.RestoreResult;
import com.forkworld.core.model.RetentionPolicy;
import com.forkworld.core.model.SnapshotInfo;
import com.forkworld.core.model.TagInfo;
import com.forkworld.core.model.VerifyReport;
import com.forkworld.core.scanner.DirtyHint;
import com.forkworld.web.ForkWorldWebServer;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone offline CLI for ForkWorld repositories.
 * Works completely independently of Minecraft for backups, restores, verification, and GC.
 */
public final class ForkWorldCli {
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private ForkWorldCli() {
    }

    public static void main(String[] args) {
        if (args.length == 0 || args[0].equals("-h") || args[0].equals("--help") || args[0].equals("help")) {
            printUsage();
            return;
        }
        String cmd = args[0];
        String[] rest = new String[args.length - 1];
        System.arraycopy(args, 1, rest, 0, rest.length);

        try {
            int exit = execute(cmd, rest);
            if (exit != 0) {
                System.exit(exit);
            }
        } catch (Exception e) {
            System.err.println("ERROR: " + e.getMessage());
            System.exit(1);
        }
    }

    static int execute(String cmd, String[] args) throws Exception {
        ParsedArgs parsed = parseArgs(args);
        return switch (cmd) {
            case "backup" -> cmdBackup(parsed);
            case "atlas", "trim-copy" -> cmdAtlas(parsed,cmd.equals("trim-copy"));
            case "list" -> cmdList(parsed);
            case "branch" -> cmdBranch(parsed);
            case "diff" -> cmdDiff(parsed);
            case "restore" -> cmdRestore(parsed);
            case "verify" -> cmdVerify(parsed);
            case "delete" -> cmdDelete(parsed);
            case "gc" -> cmdGc(parsed);
            case "stats" -> cmdStats(parsed);
            case "tag" -> cmdTag(parsed);
            case "retain" -> cmdRetain(parsed);
            case "items" -> {
                Path out = Path.of(parsed.option("out", "item-catalog.json"));
                MaterialScanner.itemCatalog(Path.of(parsed.requireOption("mods")), out,
                        Integer.parseInt(parsed.option("delay-ms", "30")));
                System.out.println("Item catalog: " + out);
                yield 0;
            }
            case "palette" -> {
                Path output = Path.of(parsed.option("out", MaterialScanner.FILE));
                var palette = MaterialScanner.generate(Path.of(parsed.requireOption("mods")), output,
                        Integer.parseInt(parsed.option("delay-ms", "20")));
                System.out.printf("Sampled %d colors from %d block definitions: %s%n",
                        palette.colors().size(), palette.definitions(), output);
                yield 0;
            }
            case "web" -> cmdWeb(parsed);
            default -> {
                System.err.println("Unknown command: " + cmd);
                printUsage();
                yield 2;
            }
        };
    }

    private static int cmdBackup(ParsedArgs args) throws Exception {
        Path world = Path.of(args.requireOption("world"));
        Path repo = Path.of(args.requireOption("repo"));
        String branch = args.option("branch", "main");
        String message = args.option("message", "");
        boolean fullScan = args.hasFlag("full-scan");
        int zstdLevel = Integer.parseInt(args.option("zstd-level", "3"));
        int ckptInterval = Integer.parseInt(args.option("checkpoint-interval", "50"));

        BackupOptions options = new BackupOptions(branch, "cli", message, fullScan, zstdLevel, ckptInterval);
        try (ForkWorldRepository r = ForkWorldRepository.open(repo)) {
            BackupResult res = r.backup(world, options, DirtyHint.empty(), EnvironmentManifest.unknown());
            System.out.println(res.formatSummary());
            if (res.isCheckpoint()) {
                System.out.println("  (materialized checkpoint snapshot)");
            }
        }
        return 0;
    }

    private static int cmdList(ParsedArgs args) throws Exception {
        Path repo = Path.of(args.requireOption("repo"));
        String branch = args.option("branch", null);
        int limit = Integer.parseInt(args.option("limit", "20"));
        try (ForkWorldRepository r = ForkWorldRepository.open(repo)) {
            List<SnapshotInfo> list = r.listSnapshots(branch, limit);
            if (list.isEmpty()) {
                System.out.println("No committed snapshots.");
                return 0;
            }
            for (SnapshotInfo s : list) {
                String ckpt = s.isCheckpoint() ? " [CKPT]" : "";
                String parent = s.parentId() == null ? "root" : ("#" + s.parentId());
                String tags = s.tags().isEmpty() ? "" : " tags=" + s.tags();
                System.out.printf("#%-4d %-10s %-19s parent=%-6s fp=%-12s %9s %6dch%s%s %s%n",
                        s.id(), s.branch(), TIME_FMT.format(Instant.ofEpochMilli(s.createdAtMillis())),
                        parent, s.shortFingerprint(), BackupResult.humanBytes(s.logicalBytes()),
                        s.chunkCount(), ckpt, tags, s.message());
            }
        }
        return 0;
    }

    private static int cmdBranch(ParsedArgs args) throws Exception {
        Path repo = Path.of(args.requireOption("repo"));
        String sub = args.positionals.isEmpty() ? "list" : args.positionals.get(0);
        try (ForkWorldRepository r = ForkWorldRepository.open(repo)) {
            switch (sub) {
                case "list" -> {
                    List<BranchInfo> branches = r.listBranches();
                    if (branches.isEmpty()) {
                        System.out.println("No branches.");
                    } else {
                        for (BranchInfo b : branches) {
                            String head = b.headSnapshotId() == null ? "(empty)" : ("#" + b.headSnapshotId());
                            System.out.printf("%-16s head=%-8s %s%n", b.name(), head, b.description());
                        }
                    }
                }
                case "create" -> {
                    if (args.positionals.size() < 2) {
                        throw new IllegalArgumentException("Usage: branch create <name> --repo <db> [--from <ref>] [--desc <text>]");
                    }
                    String name = args.positionals.get(1);
                    String from = args.option("from", null);
                    String desc = args.option("desc", "");
                    BranchInfo b = r.createBranch(name, from, desc);
                    System.out.printf("Created branch '%s' at snapshot %s%n",
                            b.name(), b.headSnapshotId() == null ? "(empty)" : ("#" + b.headSnapshotId()));
                }
                default -> throw new IllegalArgumentException("Unknown branch subcommand: " + sub);
            }
        }
        return 0;
    }

    private static int cmdDiff(ParsedArgs args) throws Exception {
        Path repo = Path.of(args.requireOption("repo"));
        if (args.positionals.size() < 2) {
            throw new IllegalArgumentException("Usage: diff --repo <db> <refA> <refB>");
        }
        try (ForkWorldRepository r = ForkWorldRepository.open(repo)) {
            DiffResult d = r.diff(args.positionals.get(0), args.positionals.get(1));
            System.out.printf("Diff #%d -> #%d%n", d.snapshotA(), d.snapshotB());
            if (d.chunkDiffsByDimension().isEmpty()) {
                System.out.println("  Chunks: no changes");
            } else {
                for (Map.Entry<String, DiffResult.DimensionChunkDiff> e : d.chunkDiffsByDimension().entrySet()) {
                    DiffResult.DimensionChunkDiff c = e.getValue();
                    System.out.printf("  %-32s +%d ~%d -%d chunks%n", e.getKey(), c.added(), c.modified(), c.deleted());
                }
            }
            System.out.printf("  Files: +%d ~%d -%d%n",
                    d.addedFiles().size(), d.modifiedFiles().size(), d.deletedFiles().size());
            if (d.envDiff().hasDifferences()) {
                System.out.println("  Environment differences detected:");
                if (d.envDiff().minecraftChange() != null) System.out.println("    MC: " + d.envDiff().minecraftChange());
                if (d.envDiff().loaderChange() != null) System.out.println("    Loader: " + d.envDiff().loaderChange());
                if (!d.envDiff().missingMods().isEmpty()) System.out.println("    Missing mods: " + d.envDiff().missingMods());
                if (!d.envDiff().addedMods().isEmpty()) System.out.println("    Added mods: " + d.envDiff().addedMods());
                if (!d.envDiff().changedVersions().isEmpty()) System.out.println("    Changed mods: " + d.envDiff().changedVersions());
            }
        }
        return 0;
    }

    private static int cmdAtlas(ParsedArgs args,boolean trim) throws Exception {
        var gson=new com.google.gson.Gson();
        String from=args.requireOption("from"), to=args.requireOption("to");
        Path out=Path.of(args.requireOption("out"));
        try(var r=ForkWorldRepository.open(Path.of(args.requireOption("repo")))) {
            if(trim) {
                var plan=gson.fromJson(java.nio.file.Files.readString(Path.of(args.requireOption("plan"))),
                        ForkWorldRepository.Plan.class);
                System.out.println(r.exportPlan(from,to,plan,out));
            } else {
                var report=r.atlas(from,to,args.options.getOrDefault("dimension","minecraft:overworld"));
                int[] counts=new int[8];
                for(int[] row:report.rows()) counts[row[2]]++;
                System.out.println("Atlas counts (0..7): "+java.util.Arrays.toString(counts));
                try(var stream=ForkWorldCli.class.getResourceAsStream("/atlas.html")) {
                    String html=new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
                    java.nio.file.Files.writeString(out,html.replace("__REPORT__",gson.toJson(report)),
                            java.nio.file.StandardOpenOption.CREATE_NEW);
                }
            }
        }
        return 0;
    }

    private static int cmdRestore(ParsedArgs args) throws Exception {
        Path repo = Path.of(args.requireOption("repo"));
        Path out = Path.of(args.requireOption("out"));
        boolean force = args.hasFlag("force");
        if (args.positionals.isEmpty()) {
            throw new IllegalArgumentException("Usage: restore --repo <db> <ref> --out <dir> [--force]");
        }
        String ref = args.positionals.get(0);
        try (ForkWorldRepository r = ForkWorldRepository.open(repo)) {
            RestoreResult res = r.restore(ref, out, null, force);
            System.out.printf("Restored snapshot #%d (%s) to %s in %d ms | %d chunks (%d mca), %d regular files, %s raw%n",
                    res.snapshotId(), res.uuid().substring(0, 8), res.targetDir(), res.durationMillis(),
                    res.restoredChunks(), res.restoredMcaFiles(), res.restoredRegularFiles(),
                    BackupResult.humanBytes(res.totalRawBytes()));
        }
        return 0;
    }

    private static int cmdVerify(ParsedArgs args) throws Exception {
        Path repo = Path.of(args.requireOption("repo"));
        String ref = args.option("ref", null);
        try (ForkWorldRepository r = ForkWorldRepository.open(repo)) {
            VerifyReport rep = r.verify(ref);
            System.out.printf("Verify %s in %d ms | checked=%d valid=%d corrupt=%d missing=%d (%s raw)%n",
                    rep.ok() ? "OK" : "FAILED", rep.durationMillis(),
                    rep.checkedBlobs(), rep.validBlobs(), rep.corruptBlobs(), rep.missingBlobs(),
                    BackupResult.humanBytes(rep.totalRawBytesChecked()));
            for (String err : rep.errors()) {
                System.err.println("  ! " + err);
            }
            return rep.ok() ? 0 : 1;
        }
    }

    private static int cmdDelete(ParsedArgs args) throws Exception {
        Path repo = Path.of(args.requireOption("repo"));
        if (args.positionals.isEmpty()) {
            throw new IllegalArgumentException("Usage: delete --repo <db> <ref>");
        }
        String ref = args.positionals.get(0);
        try (ForkWorldRepository r = ForkWorldRepository.open(repo)) {
            r.deleteSnapshot(ref);
            System.out.println("Deleted snapshot " + ref);
        }
        return 0;
    }

    private static int cmdGc(ParsedArgs args) throws Exception {
        Path repo = Path.of(args.requireOption("repo"));
        boolean vacuum = args.hasFlag("vacuum");
        String delRef = args.option("delete", null);
        try (ForkWorldRepository r = ForkWorldRepository.open(repo)) {
            if (delRef != null) {
                r.deleteSnapshot(delRef);
                System.out.println("Deleted snapshot " + delRef);
            }
            GcStats g = r.gc(vacuum);
            System.out.printf("GC completed in %d ms | blobs: %d -> %d (deleted %d) | reclaimed %s stored (%s raw) | db: %s -> %s%n",
                    g.durationMillis(), g.totalBlobsBefore(), g.totalBlobsBefore() - g.deletedBlobs(), g.deletedBlobs(),
                    BackupResult.humanBytes(g.reclaimedStoredBytes()), BackupResult.humanBytes(g.reclaimedRawBytes()),
                    BackupResult.humanBytes(g.dbBytesBefore()), BackupResult.humanBytes(g.dbBytesAfter()));
        }
        return 0;
    }

    private static int cmdStats(ParsedArgs args) throws Exception {
        Path repo = Path.of(args.requireOption("repo"));
        try (ForkWorldRepository r = ForkWorldRepository.open(repo)) {
            RepositoryStats s = r.stats();
            System.out.printf("Snapshots: %d | Branches: %d | Unique blobs: %d%n",
                    s.snapshotCount(), s.branchCount(), s.uniqueBlobs());
            System.out.printf("Raw data (unique): %s | Stored (compressed): %s (%.1f%% of raw)%n",
                    BackupResult.humanBytes(s.totalRawBytes()),
                    BackupResult.humanBytes(s.totalStoredBytes()),
                    s.compressionRatio() * 100.0);
            System.out.printf("DB file: %s | WAL file: %s%n",
                    BackupResult.humanBytes(s.dbFileBytes()),
                    BackupResult.humanBytes(s.walFileBytes()));
            if (!s.latestChunkCountsByDimension().isEmpty()) {
                System.out.println("Latest snapshot chunks by dimension:");
                for (Map.Entry<String, Long> e : s.latestChunkCountsByDimension().entrySet()) {
                    System.out.printf("  %-32s %d chunks%n", e.getKey(), e.getValue());
                }
            }
        }
        return 0;
    }

    private static int cmdTag(ParsedArgs args) throws Exception {
        Path repo = Path.of(args.requireOption("repo"));
        String sub = args.positionals.isEmpty() ? "list" : args.positionals.get(0);
        try (ForkWorldRepository r = ForkWorldRepository.open(repo)) {
            switch (sub) {
                case "list" -> {
                    List<TagInfo> tags = r.listTags();
                    if (tags.isEmpty()) {
                        System.out.println("No tags.");
                    } else {
                        for (TagInfo t : tags) {
                            System.out.printf("%-20s -> #%-4d %s%n", t.name(), t.snapshotId(), t.note());
                        }
                    }
                }
                case "add" -> {
                    if (args.positionals.size() < 3) {
                        throw new IllegalArgumentException("Usage: tag add <name> <ref> --repo <db> [--note <text>]");
                    }
                    TagInfo t = r.createTag(args.positionals.get(1), args.positionals.get(2), args.option("note", ""));
                    System.out.printf("Tagged snapshot #%d as '%s'%n", t.snapshotId(), t.name());
                }
                case "remove" -> {
                    if (args.positionals.size() < 2) {
                        throw new IllegalArgumentException("Usage: tag remove <name> --repo <db>");
                    }
                    boolean ok = r.deleteTag(args.positionals.get(1));
                    System.out.println(ok ? "Removed tag." : "Tag not found.");
                }
                default -> throw new IllegalArgumentException("Unknown tag subcommand: " + sub);
            }
        }
        return 0;
    }

    private static int cmdRetain(ParsedArgs args) throws Exception {
        Path repo = Path.of(args.requireOption("repo"));
        String branch = args.option("branch", "main");
        int keepLatest = Integer.parseInt(args.option("keep-latest", "24"));
        int keepHourly = Integer.parseInt(args.option("keep-hourly", "12"));
        int keepDaily = Integer.parseInt(args.option("keep-daily", "7"));
        int keepWeekly = Integer.parseInt(args.option("keep-weekly", "4"));
        RetentionPolicy policy = new RetentionPolicy(keepLatest, keepHourly, keepDaily, keepWeekly);
        try (ForkWorldRepository r = ForkWorldRepository.open(repo)) {
            int pruned = r.pruneWithPolicy(branch, policy);
            GcStats gc = r.gc(args.hasFlag("vacuum"));
            System.out.printf("Retain [%s] pruned %d snapshot(s), GC reclaimed %s stored%n",
                    branch, pruned, BackupResult.humanBytes(gc.reclaimedStoredBytes()));
        }
        return 0;
    }

    private static int cmdWeb(ParsedArgs args) throws Exception {
        Path repo = Path.of(args.requireOption("repo"));
        String host = args.option("host", "127.0.0.1");
        int port = Integer.parseInt(args.option("port", "8765"));
        String token = args.option("token", null);
        String modsOpt = args.option("mods", null);
        Path repoParent = repo.toAbsolutePath().normalize().getParent();
        try (ForkWorldRepository r = ForkWorldRepository.open(repo);
             com.forkworld.core.render.ModAssetCache assetCache = new com.forkworld.core.render.ModAssetCache(
                     repoParent.resolve("asset-cache"),
                     repo.resolveSibling(com.forkworld.core.render.MaterialScanner.FILE),
                     modsOpt == null ? null : Path.of(modsOpt));
             ForkWorldWebServer web = new ForkWorldWebServer(r, null, repoParent.resolve("exports"),
                     host, port, token)) {
            String playerWorld = args.option("player-world", null);
            if (playerWorld != null)
                web.enablePlayerRecovery(new com.forkworld.web.PlayerRecovery(repo, Path.of(playerWorld), null));
            web.configureTileConcurrency(Integer.parseInt(args.option("tile-concurrency", "2")));
            web.configureTerrain(Integer.parseInt(args.option("terrain-disk-mib", "512")),
                    false, true, true, () -> false);
            web.attachAssetCache(assetCache);
            String cleanupWorld = args.option("cleanup-world", null);
            if (cleanupWorld != null) {
                Path root = Path.of(cleanupWorld);
                Path backups = Path.of(args.option("cleanup-backups",repo.toAbsolutePath().resolveSibling("region-backups").toString()));
                web.enableCleanup(new com.forkworld.web.CleanupManager(r,root,backups,false));
            }
            web.start();
            System.out.println("ForkWorld Web UI running at: " + web.accessUrl());
            System.out.println("Press Ctrl+C to stop.");
            Thread.currentThread().join();
        }
        return 0;
    }

    private static void printUsage() {
        System.out.println("""
                ForkWorld CLI — Chunk-level CAS backup & world version control
                Commands:
                  backup  --world <dir> --repo <db> [--branch main] [--message "..."] [--full-scan] [--zstd-level 3]
                  list    --repo <db> [--branch <name>] [--limit 20]
                  branch  list --repo <db>
                  branch  create <name> --repo <db> [--from <ref>] [--desc "..."]
                  tag     list | add <name> <ref> | remove <name> --repo <db>
                  retain  --repo <db> [--branch main] [--keep-latest 24] [--keep-hourly 12] [--keep-daily 7] [--keep-weekly 4]
                  diff    --repo <db> <refA> <refB>
                  atlas --repo <copy.db> --from <ref> --to <ref> [--dimension minecraft:overworld] --out map.html
                  trim-copy --repo <copy.db> --from <ref> --to <ref> --plan plan.json --out <new-dir>
                  restore --repo <db> <ref> --out <dir> [--force]
                  verify  --repo <db> [--ref <ref>]
                  delete  --repo <db> <ref>
                  gc      --repo <db> [--delete <ref>] [--vacuum]
                  stats   --repo <db>
                  items   --mods <jar-or-directory> [--out item-catalog.json] [--delay-ms 30]
                  palette --mods <jar-or-directory> [--out terrain-palette.json] [--delay-ms 20]
                  web     --repo <db> [--host 127.0.0.1] [--port 8765] [--token <secret>] [--player-world <stopped-world>] [--mods <dir>]
                          [--terrain-disk-mib 512] [--tile-concurrency 2]
                          [--cleanup-world <stopped-world> [--cleanup-backups <directory>]]
                """);
    }

    private record ParsedArgs(Map<String, String> options, List<String> flags, List<String> positionals) {
        String option(String key, String def) {
            return options.getOrDefault(key, def);
        }

        String requireOption(String key) {
            String v = options.get(key);
            if (v == null || v.isBlank()) {
                throw new IllegalArgumentException("Missing required option --" + key);
            }
            return v;
        }

        boolean hasFlag(String key) {
            return flags.contains(key);
        }
    }

    private static ParsedArgs parseArgs(String[] args) {
        Map<String, String> options = new HashMap<>();
        List<String> flags = new ArrayList<>();
        List<String> positionals = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.startsWith("--")) {
                String key = a.substring(2);
                int eq = key.indexOf('=');
                if (eq >= 0) {
                    options.put(key.substring(0, eq), key.substring(eq + 1));
                } else if (i + 1 < args.length && !args[i + 1].startsWith("--")
                        && !key.equals("full-scan") && !key.equals("force") && !key.equals("vacuum")) {
                    options.put(key, args[++i]);
                } else {
                    flags.add(key);
                }
            } else {
                positionals.add(a);
            }
        }
        return new ParsedArgs(options, flags, positionals);
    }
}
