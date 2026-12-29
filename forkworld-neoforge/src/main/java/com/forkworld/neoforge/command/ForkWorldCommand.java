package com.forkworld.neoforge.command;

import com.forkworld.core.model.BackupResult;
import com.forkworld.core.model.BranchInfo;
import com.forkworld.core.model.ChunkHistoryEntry;
import com.forkworld.core.model.DiffResult;
import com.forkworld.core.model.EnvironmentManifest;
import com.forkworld.core.model.GcStats;
import com.forkworld.core.model.RepositoryStats;
import com.forkworld.core.model.RestoreResult;
import com.forkworld.core.model.RetentionPolicy;
import com.forkworld.core.model.SnapshotInfo;
import com.forkworld.core.model.TagInfo;
import com.forkworld.core.model.VerifyReport;
import com.forkworld.neoforge.backup.DirtyRegionTracker;
import com.forkworld.neoforge.backup.OnlineBackupCoordinator;
import com.forkworld.neoforge.config.ForkWorldConfig;
import com.forkworld.web.WebServerBridge;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.level.ChunkPos;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * Rich clickable OP (LEVEL_ADMINS) command tree for ForkWorld.
 * Uses vanilla MC ClickEvent/HoverEvent so unmodded clients get a friendly interactive UI.
 */
public final class ForkWorldCommand {
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private ForkWorldCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, OnlineBackupCoordinator coord) {
        dispatcher.register(Commands.literal("forkworld")
                .requires(Commands.hasPermission(Commands.LEVEL_ADMINS))

                .then(Commands.literal("status")
                        .executes(ctx -> {
                            CommandSourceStack src = ctx.getSource();
                            DirtyRegionTracker t = DirtyRegionTracker.getInstance();
                            MutableComponent line = Component.literal(String.format(
                                    "[ForkWorld] ready=%s busy=%s branch='%s' baseline=%s mixin=%s dirty=%d chunks/%d regions (events=%d) web=%s ",
                                    coord.isReady(), coord.isBusy(), coord.activeBranch(),
                                    t.hasBaseline(), t.isEnabled(),
                                    t.pendingDirtyChunks(), t.pendingDirtyRegions(), t.totalMarkedEvents(),
                                    coord.isWebRunning() ? "ON" : "OFF"
                            )).withStyle(ChatFormatting.GRAY);
                            line.append(ChatUi.button("备份", ChatFormatting.GREEN, "/forkworld backup", "立即触发在线一致性增量快照"));
                            line.append(" ");
                            line.append(ChatUi.button("列表", ChatFormatting.AQUA, "/forkworld list", "查看近期快照与指纹"));
                            line.append(" ");
                            line.append(ChatUi.button("校验", ChatFormatting.YELLOW, "/forkworld verify", "校验全部 Blob SHA-256 完整性"));
                            if (coord.isWebRunning() && coord.webAccessUrl() != null) {
                                line.append(" ");
                                line.append(ChatUi.copyButton("复制Web链接", ChatFormatting.LIGHT_PURPLE,
                                        coord.webAccessUrl(), "点击复制带鉴权 Token 的 Web 面板地址"));
                            }
                            src.sendSuccess(() -> line, false);
                            src.sendSuccess(() -> Component.literal("  repo=" + coord.repoPath() + " | last=" + coord.lastSummary())
                                    .withStyle(ChatFormatting.DARK_GRAY), false);
                            return 1;
                        }))

                .then(Commands.literal("backup")
                        .executes(ctx -> {
                            CommandSourceStack src = ctx.getSource();
                            coord.triggerBackup(src.getServer(), "manual", "", false,
                                    msg -> src.sendSuccess(() -> msg, true));
                            return 1;
                        })
                        .then(Commands.literal("full")
                                .executes(ctx -> {
                                    CommandSourceStack src = ctx.getSource();
                                    coord.triggerBackup(src.getServer(), "manual", "full-scan", true,
                                            msg -> src.sendSuccess(() -> msg, true));
                                    return 1;
                                })
                                .then(Commands.argument("message", StringArgumentType.greedyString())
                                        .executes(ctx -> {
                                            CommandSourceStack src = ctx.getSource();
                                            String m = StringArgumentType.getString(ctx, "message");
                                            coord.triggerBackup(src.getServer(), "manual", m, true,
                                                    msg -> src.sendSuccess(() -> msg, true));
                                            return 1;
                                        })))
                        .then(Commands.argument("message", StringArgumentType.greedyString())
                                .executes(ctx -> {
                                    CommandSourceStack src = ctx.getSource();
                                    String m = StringArgumentType.getString(ctx, "message");
                                    coord.triggerBackup(src.getServer(), "manual", m, false,
                                            msg -> src.sendSuccess(() -> msg, true));
                                    return 1;
                                })))

                .then(Commands.literal("stats")
                        .executes(ctx -> {
                            CommandSourceStack src = ctx.getSource();
                            coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, false), repo -> {
                                RepositoryStats s = repo.stats();
                                return Component.literal(String.format(
                                        "[ForkWorld] snapshots=%d branches=%d blobs=%d | raw=%s stored=%s (%.1f%%) | db=%s wal=%s",
                                        s.snapshotCount(), s.branchCount(), s.uniqueBlobs(),
                                        BackupResult.humanBytes(s.totalRawBytes()),
                                        BackupResult.humanBytes(s.totalStoredBytes()),
                                        s.compressionRatio() * 100.0,
                                        BackupResult.humanBytes(s.dbFileBytes()),
                                        BackupResult.humanBytes(s.walFileBytes())
                                ));
                            });
                            return 1;
                        }))

                .then(Commands.literal("list")
                        .executes(ctx -> listSnapshots(ctx.getSource(), coord, null, 8))
                        .then(Commands.argument("limit", IntegerArgumentType.integer(1, 50))
                                .executes(ctx -> listSnapshots(ctx.getSource(), coord, null,
                                        IntegerArgumentType.getInteger(ctx, "limit"))))
                        .then(Commands.argument("branch", StringArgumentType.word())
                                .executes(ctx -> listSnapshots(ctx.getSource(), coord,
                                        StringArgumentType.getString(ctx, "branch"), 8))))

                .then(Commands.literal("tag")
                        .then(Commands.literal("list")
                                .executes(ctx -> {
                                    CommandSourceStack src = ctx.getSource();
                                    coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, false), repo -> {
                                        List<TagInfo> tags = repo.listTags();
                                        if (tags.isEmpty()) return Component.literal("[ForkWorld] No tags yet.");
                                        MutableComponent out = Component.literal("[ForkWorld] Tags:");
                                        for (TagInfo t : tags) {
                                            out.append(Component.literal(String.format("%n  %s -> #%d %s", t.name(), t.snapshotId(), t.note())));
                                        }
                                        return out;
                                    });
                                    return 1;
                                }))
                        .then(Commands.literal("add")
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .then(Commands.argument("ref", StringArgumentType.word())
                                                .executes(ctx -> addTag(ctx.getSource(), coord,
                                                        StringArgumentType.getString(ctx, "name"),
                                                        StringArgumentType.getString(ctx, "ref"), ""))
                                                .then(Commands.argument("note", StringArgumentType.greedyString())
                                                        .executes(ctx -> addTag(ctx.getSource(), coord,
                                                                StringArgumentType.getString(ctx, "name"),
                                                                StringArgumentType.getString(ctx, "ref"),
                                                                StringArgumentType.getString(ctx, "note")))))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .executes(ctx -> {
                                            CommandSourceStack src = ctx.getSource();
                                            String name = StringArgumentType.getString(ctx, "name");
                                            coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, true), repo -> {
                                                boolean ok = repo.deleteTag(name);
                                                return Component.literal(ok ? "[ForkWorld] Removed tag '" + name + "'." : "[ForkWorld] Tag not found.");
                                            });
                                            return 1;
                                        }))))

                .then(Commands.literal("web")
                        .executes(ctx -> sendWebStatus(ctx.getSource(), coord))
                        .then(Commands.literal("status").executes(ctx -> sendWebStatus(ctx.getSource(), coord)))
                        .then(Commands.literal("token").executes(ctx -> sendWebStatus(ctx.getSource(), coord)))
                        .then(Commands.literal("start")
                                .executes(ctx -> {
                                    CommandSourceStack src = ctx.getSource();
                                    try {
                                        String url = coord.startWebServer();
                                        MutableComponent c = Component.literal("[ForkWorld] Web UI started: ")
                                                .append(ChatUi.copyButton("复制链接", ChatFormatting.GREEN, url, url))
                                                .append(" ")
                                                .append(ChatUi.urlButton("打开", ChatFormatting.AQUA, url, url));
                                        src.sendSuccess(() -> c, false);
                                    } catch (Exception e) {
                                        src.sendFailure(Component.literal("[ForkWorld] Failed starting Web UI: " + e.getMessage()));
                                    }
                                    return 1;
                                }))
                        .then(Commands.literal("stop")
                                .executes(ctx -> {
                                    coord.stopWebServer();
                                    ctx.getSource().sendSuccess(() -> Component.literal("[ForkWorld] Web UI stopped."), false);
                                    return 1;
                                })))

                .then(Commands.literal("retain")
                        .executes(ctx -> {
                            CommandSourceStack src = ctx.getSource();
                            coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, true), repo -> {
                                RetentionPolicy p = new RetentionPolicy(
                                        ForkWorldConfig.RETAIN_KEEP_LATEST.get(),
                                        ForkWorldConfig.RETAIN_KEEP_HOURLY.get(),
                                        ForkWorldConfig.RETAIN_KEEP_DAILY.get(),
                                        ForkWorldConfig.RETAIN_KEEP_WEEKLY.get()
                                );
                                int pruned = repo.pruneWithPolicy(coord.activeBranch(), p);
                                GcStats gc = repo.gc(false);
                                return Component.literal(String.format(
                                        "[ForkWorld] GFS retain [%s]: pruned=%d, GC deleted=%d blobs (reclaimed %s)",
                                        coord.activeBranch(), pruned, gc.deletedBlobs(),
                                        BackupResult.humanBytes(gc.reclaimedStoredBytes())
                                ));
                            });
                            return 1;
                        }))

                .then(Commands.literal("branch")
                        .then(Commands.literal("list")
                                .executes(ctx -> {
                                    CommandSourceStack src = ctx.getSource();
                                    coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, false), repo -> {
                                        List<BranchInfo> list = repo.listBranches();
                                        if (list.isEmpty()) return Component.literal("[ForkWorld] No branches yet.");
                                        MutableComponent sb = Component.literal("[ForkWorld] Branches:");
                                        for (BranchInfo b : list) {
                                            boolean act = b.name().equals(coord.activeBranch());
                                            String head = b.headSnapshotId() == null ? "(empty)" : "#" + b.headSnapshotId();
                                            sb.append(Component.literal("\n" + (act ? " * " : "   ") + b.name() + " -> " + head + " "));
                                            if (!act) {
                                                sb.append(ChatUi.button("切换", ChatFormatting.AQUA, "/forkworld branch switch " + b.name(),
                                                        "切换后续新快照写入分支 '" + b.name() + "'"));
                                            }
                                        }
                                        return sb;
                                    });
                                    return 1;
                                }))
                        .then(Commands.literal("create")
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .executes(ctx -> {
                                            CommandSourceStack src = ctx.getSource();
                                            String name = StringArgumentType.getString(ctx, "name");
                                            coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, true), repo -> {
                                                BranchInfo b = repo.createBranch(name, coord.activeBranch(), "created in-game");
                                                return Component.literal("[ForkWorld] Created branch '" + b.name()
                                                        + "' at " + (b.headSnapshotId() == null ? "(empty)" : "#" + b.headSnapshotId()));
                                            });
                                            return 1;
                                        })
                                        .then(Commands.argument("fromRef", StringArgumentType.word())
                                                .executes(ctx -> {
                                                    CommandSourceStack src = ctx.getSource();
                                                    String name = StringArgumentType.getString(ctx, "name");
                                                    String from = StringArgumentType.getString(ctx, "fromRef");
                                                    coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, true), repo -> {
                                                        BranchInfo b = repo.createBranch(name, from, "created in-game");
                                                        return Component.literal("[ForkWorld] Created branch '" + b.name()
                                                                + "' at " + (b.headSnapshotId() == null ? "(empty)" : "#" + b.headSnapshotId()));
                                                    });
                                                    return 1;
                                                }))))
                        .then(Commands.literal("switch")
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .executes(ctx -> {
                                            CommandSourceStack src = ctx.getSource();
                                            String name = StringArgumentType.getString(ctx, "name");
                                            coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, true),
                                                    repo -> coord.switchBranch(name));
                                            return 1;
                                        }))))

                .then(Commands.literal("chunk")
                        .then(Commands.literal("history")
                                .executes(ctx -> {
                                    CommandSourceStack src = ctx.getSource();
                                    ChunkPos cp = ChunkPos.containing(net.minecraft.core.BlockPos.containing(src.getPosition()));
                                    String dim = src.getLevel().dimension().identifier().toString();
                                    return chunkHistory(src, coord, dim, cp.x(), cp.z());
                                })
                                .then(Commands.argument("x", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .executes(ctx -> {
                                                    CommandSourceStack src = ctx.getSource();
                                                    String dim = src.getLevel().dimension().identifier().toString();
                                                    return chunkHistory(src, coord, dim,
                                                            IntegerArgumentType.getInteger(ctx, "x"),
                                                            IntegerArgumentType.getInteger(ctx, "z"));
                                                }))))
                        .then(Commands.literal("restore")
                                .then(Commands.argument("ref", StringArgumentType.word())
                                        .then(Commands.argument("x1", IntegerArgumentType.integer())
                                                .then(Commands.argument("z1", IntegerArgumentType.integer())
                                                        .executes(ctx -> previewRestore(ctx.getSource(), coord,
                                                                StringArgumentType.getString(ctx, "ref"),
                                                                ctx.getSource().getLevel().dimension().identifier().toString(),
                                                                IntegerArgumentType.getInteger(ctx, "x1"),
                                                                IntegerArgumentType.getInteger(ctx, "z1"),
                                                                IntegerArgumentType.getInteger(ctx, "x1"),
                                                                IntegerArgumentType.getInteger(ctx, "z1")))
                                                        .then(Commands.argument("x2", IntegerArgumentType.integer())
                                                                .then(Commands.argument("z2", IntegerArgumentType.integer())
                                                                        .executes(ctx -> previewRestore(ctx.getSource(), coord,
                                                                                StringArgumentType.getString(ctx, "ref"),
                                                                                ctx.getSource().getLevel().dimension().identifier().toString(),
                                                                                IntegerArgumentType.getInteger(ctx, "x1"),
                                                                                IntegerArgumentType.getInteger(ctx, "z1"),
                                                                                IntegerArgumentType.getInteger(ctx, "x2"),
                                                                                IntegerArgumentType.getInteger(ctx, "z2")))))))))
                        .then(Commands.literal("reset")
                                .then(Commands.argument("x1", IntegerArgumentType.integer())
                                        .then(Commands.argument("z1", IntegerArgumentType.integer())
                                                .executes(ctx -> previewReset(ctx.getSource(), coord,
                                                        ctx.getSource().getLevel().dimension().identifier().toString(),
                                                        IntegerArgumentType.getInteger(ctx, "x1"),
                                                        IntegerArgumentType.getInteger(ctx, "z1"),
                                                        IntegerArgumentType.getInteger(ctx, "x1"),
                                                        IntegerArgumentType.getInteger(ctx, "z1")))
                                                .then(Commands.argument("x2", IntegerArgumentType.integer())
                                                        .then(Commands.argument("z2", IntegerArgumentType.integer())
                                                                .executes(ctx -> previewReset(ctx.getSource(), coord,
                                                                        ctx.getSource().getLevel().dimension().identifier().toString(),
                                                                        IntegerArgumentType.getInteger(ctx, "x1"),
                                                                        IntegerArgumentType.getInteger(ctx, "z1"),
                                                                        IntegerArgumentType.getInteger(ctx, "x2"),
                                                                        IntegerArgumentType.getInteger(ctx, "z2")))))))))

                .then(Commands.literal("confirm")
                        .then(Commands.argument("token", StringArgumentType.word())
                                .executes(ctx -> {
                                    CommandSourceStack src = ctx.getSource();
                                    String token = StringArgumentType.getString(ctx, "token");
                                    coord.confirmHot(src.getServer(), token, msg -> src.sendSuccess(() -> msg, true));
                                    return 1;
                                })))

                .then(Commands.literal("diff")
                        .then(Commands.argument("refA", StringArgumentType.word())
                                .then(Commands.argument("refB", StringArgumentType.word())
                                        .executes(ctx -> {
                                            CommandSourceStack src = ctx.getSource();
                                            String a = StringArgumentType.getString(ctx, "refA");
                                            String b = StringArgumentType.getString(ctx, "refB");
                                            coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, false), repo -> {
                                                DiffResult d = repo.diff(a, b);
                                                StringBuilder sb = new StringBuilder();
                                                sb.append("[ForkWorld] Diff #").append(d.snapshotA()).append(" -> #").append(d.snapshotB());
                                                for (Map.Entry<String, DiffResult.DimensionChunkDiff> e : d.chunkDiffsByDimension().entrySet()) {
                                                    var c = e.getValue();
                                                    sb.append(String.format("%n  %s: +%d ~%d -%d chunks", e.getKey(), c.added(), c.modified(), c.deleted()));
                                                }
                                                sb.append(String.format("%n  Files: +%d ~%d -%d",
                                                        d.addedFiles().size(), d.modifiedFiles().size(), d.deletedFiles().size()));
                                                return Component.literal(sb.toString());
                                            });
                                            return 1;
                                        }))))

                .then(Commands.literal("export")
                        .then(Commands.argument("ref", StringArgumentType.word())
                                .executes(ctx -> runExport(ctx.getSource(), coord,
                                        StringArgumentType.getString(ctx, "ref"),
                                        "snapshot-" + StringArgumentType.getString(ctx, "ref") + "-" + System.currentTimeMillis()))
                                .then(Commands.argument("outputName", StringArgumentType.word())
                                        .executes(ctx -> runExport(ctx.getSource(), coord,
                                                StringArgumentType.getString(ctx, "ref"),
                                                StringArgumentType.getString(ctx, "outputName"))))))

                .then(Commands.literal("verify")
                        .executes(ctx -> runVerify(ctx.getSource(), coord, null))
                        .then(Commands.argument("ref", StringArgumentType.word())
                                .executes(ctx -> runVerify(ctx.getSource(), coord, StringArgumentType.getString(ctx, "ref")))))

                .then(Commands.literal("assets")
                        .executes(ctx -> showAssetsStatus(ctx.getSource(), coord))
                        .then(Commands.literal("status")
                                .executes(ctx -> showAssetsStatus(ctx.getSource(), coord)))
                        .then(Commands.literal("scan")
                                .executes(ctx -> {
                                    coord.triggerAssetScan(ctx.getSource().getServer(), false,
                                            msg -> ctx.getSource().sendSuccess(() -> msg, true));
                                    return 1;
                                })
                                .then(Commands.literal("full")
                                        .executes(ctx -> {
                                            coord.triggerAssetScan(ctx.getSource().getServer(), true,
                                                    msg -> ctx.getSource().sendSuccess(() -> msg, true));
                                            return 1;
                                        }))))

                .then(Commands.literal("gc")
                        .executes(ctx -> {
                            CommandSourceStack src = ctx.getSource();
                            coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, true), repo -> {
                                GcStats g = repo.gc(false);
                                return Component.literal(String.format(
                                        "[ForkWorld] GC OK (%d ms): deleted %d/%d blobs, reclaimed %s stored, db=%s -> %s",
                                        g.durationMillis(), g.deletedBlobs(), g.totalBlobsBefore(),
                                        BackupResult.humanBytes(g.reclaimedStoredBytes()),
                                        BackupResult.humanBytes(g.dbBytesBefore()),
                                        BackupResult.humanBytes(g.dbBytesAfter())
                                ));
                            });
                            return 1;
                        }))
        );
    }

    private static int listSnapshots(CommandSourceStack src, OnlineBackupCoordinator coord, String branch, int limit) {
        coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, false), repo -> {
            List<SnapshotInfo> list = repo.listSnapshots(branch, limit);
            if (list.isEmpty()) return Component.literal("[ForkWorld] No committed snapshots.");
            MutableComponent out = Component.literal("[ForkWorld] Recent snapshots:");
            for (SnapshotInfo s : list) {
                String tooltip = String.format("UUID: %s\n根指纹: %s\n逻辑大小: %s\n区块数: %d\n玩家文件: %d\n热点: %s\nMods: %d (%s)",
                        s.uuid(), s.contentHash(), BackupResult.humanBytes(s.logicalBytes()),
                        s.chunkCount(), s.playerCount(), s.hotspotSummary(),
                        s.envManifest().mods().size(), s.envManifest().minecraftVersion());
                out.append("\n  ");
                out.append(ChatUi.hoverText(
                        String.format("#%d [%s] %s %s %s", s.id(), s.branch(), s.shortFingerprint(),
                                TIME_FMT.format(Instant.ofEpochMilli(s.createdAtMillis())),
                                s.tags().isEmpty() ? "" : s.tags()),
                        s.isCheckpoint() ? ChatFormatting.LIGHT_PURPLE : ChatFormatting.WHITE,
                        tooltip
                ));
                out.append(" ");
                out.append(ChatUi.button("导出", ChatFormatting.AQUA, "/forkworld export " + s.id(), "导出快照 #" + s.id() + " 到独立目录"));
                out.append(" ");
                out.append(ChatUi.suggestButton("标签", ChatFormatting.YELLOW, "/forkworld tag add <名> " + s.id(), "为该快照添加保护标签"));
                if (!s.message().isBlank()) {
                    out.append(Component.literal(" " + s.message()).withStyle(ChatFormatting.GRAY));
                }
            }
            return out;
        });
        return 1;
    }

    private static int addTag(CommandSourceStack src, OnlineBackupCoordinator coord, String name, String ref, String note) {
        coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, true), repo -> {
            TagInfo t = repo.createTag(name, ref, note);
            return Component.literal("[ForkWorld] Tagged #" + t.snapshotId() + " as '" + t.name() + "' (protected from auto-prune).");
        });
        return 1;
    }

    private static int sendWebStatus(CommandSourceStack src, OnlineBackupCoordinator coord) {
        if (!coord.isWebRunning()) {
            MutableComponent c = Component.literal("[ForkWorld] Web UI is STOPPED. ")
                    .append(ChatUi.button("启动", ChatFormatting.GREEN, "/forkworld web start", "启动内嵌 Web 可视化管理面板"));
            src.sendSuccess(() -> c, false);
            return 1;
        }
        String url = coord.webAccessUrl();
        MutableComponent c = Component.literal("[ForkWorld] Web UI RUNNING: ")
                .append(ChatUi.urlButton(url, ChatFormatting.AQUA, url, "在浏览器中打开 Web 管理面板"))
                .append(" ")
                .append(ChatUi.copyButton("复制", ChatFormatting.GREEN, url, "复制完整 URL (含 Token)"))
                .append(" ")
                .append(ChatUi.button("停止", ChatFormatting.RED, "/forkworld web stop", "停止 Web 服务"));
        src.sendSuccess(() -> c, false);
        return 1;
    }

    private static int chunkHistory(CommandSourceStack src, OnlineBackupCoordinator coord, String dim, int x, int z) {
        coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, false), repo -> {
            List<ChunkHistoryEntry> list = repo.getChunkHistory(dim, x, z, 15);
            if (list.isEmpty()) {
                return Component.literal("[ForkWorld] No history recorded for " + dim + " (" + x + ", " + z + ").");
            }
            MutableComponent out = Component.literal("[ForkWorld] History for " + dim + " chunk (" + x + ", " + z + "):");
            for (ChunkHistoryEntry h : list) {
                out.append(Component.literal(String.format("%n  #%d [%s] %s %s %s ",
                        h.snapshotId(), h.branch(), TIME_FMT.format(Instant.ofEpochMilli(h.createdAtMillis())),
                        h.deleted() ? "DELETED" : BackupResult.humanBytes(h.rawSize()), h.hashPrefix())));
                if (!h.deleted()) {
                    out.append(ChatUi.button("热回滚至此", ChatFormatting.GOLD,
                            "/forkworld chunk restore " + h.snapshotId() + " " + x + " " + z,
                            "预览将此区块热回滚至快照 #" + h.snapshotId()));
                }
            }
            return out;
        });
        return 1;
    }

    private static int previewRestore(CommandSourceStack src, OnlineBackupCoordinator coord, String ref,
                                      String dim, int x1, int z1, int x2, int z2) {
        coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, false), repo -> {
            WebServerBridge.HotOpPreview pv = coord.hotChunkService().previewRestore(src.getServer(), ref, dim, x1, z1, x2, z2);
            MutableComponent out = Component.literal(String.format(
                    "[ForkWorld] 预览热回滚: %s (%d,%d)..(%d,%d) 共 %d 区块 (已加载=%d, 未加载=%d, 自动保护快照=%s, 将疏散玩家=%s) ",
                    pv.dimension(), pv.x1(), pv.z1(), pv.x2(), pv.z2(),
                    pv.totalChunks(), pv.loadedChunks(), pv.unloadedChunks(),
                    pv.autoBackupEnabled() ? "开" : "关",
                    pv.affectedPlayers().isEmpty() ? "无" : pv.affectedPlayers()
            )).withStyle(ChatFormatting.YELLOW);
            int available = pv.totalChunks() - pv.missing().size();
            out.append(Component.literal("可恢复 " + available + "，缺失 " + pv.missing().size() + " 块保留现状。"));
            if (available == 0) return out;
            out.append(ChatUi.button("确认执行", ChatFormatting.RED, "/forkworld confirm " + pv.token(),
                    "Token: " + pv.token() + " (60 秒内有效)"));
            return out;
        });
        return 1;
    }

    private static int previewReset(CommandSourceStack src, OnlineBackupCoordinator coord,
                                    String dim, int x1, int z1, int x2, int z2) {
        coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, false), repo -> {
            WebServerBridge.HotOpPreview pv = coord.hotChunkService().previewReset(src.getServer(), dim, x1, z1, x2, z2);
            MutableComponent out = Component.literal(String.format(
                    "[ForkWorld] 预览删区重置: %s (%d,%d)..(%d,%d) 共 %d 区块 (已加载=%d [停服清理], 未加载=%d [立即清理], 自动保护快照=%s, 将疏散玩家=%s) ",
                    pv.dimension(), pv.x1(), pv.z1(), pv.x2(), pv.z2(),
                    pv.totalChunks(), pv.loadedChunks(), pv.unloadedChunks(),
                    pv.autoBackupEnabled() ? "开" : "关",
                    pv.affectedPlayers().isEmpty() ? "无" : pv.affectedPlayers()
            )).withStyle(ChatFormatting.RED);
            out.append(ChatUi.button("确认重置", ChatFormatting.DARK_RED, "/forkworld confirm " + pv.token(),
                    "Token: " + pv.token() + " (60 秒内有效)"));
            return out;
        });
        return 1;
    }

    private static int runExport(CommandSourceStack src, OnlineBackupCoordinator coord, String ref, String outputName) {
        coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, true), repo -> {
            RestoreResult res = coord.exportSnapshot(ref, outputName);
            StringBuilder sb = new StringBuilder(String.format(
                    "[ForkWorld] Exported #%d to %s (%d ms): %d chunks (%d mca), %d files, %s raw",
                    res.snapshotId(), res.targetDir(), res.durationMillis(),
                    res.restoredChunks(), res.restoredMcaFiles(), res.restoredRegularFiles(),
                    BackupResult.humanBytes(res.totalRawBytes())
            ));
            EnvironmentManifest.EnvironmentDiff diff = res.envDiff();
            if (diff.hasDifferences()) {
                sb.append("\n  [WARNING] Mod environment differs from snapshot:");
                if (diff.minecraftChange() != null) sb.append(" MC ").append(diff.minecraftChange());
                if (!diff.missingMods().isEmpty()) sb.append(" missing=").append(diff.missingMods().size());
                if (!diff.addedMods().isEmpty()) sb.append(" added=").append(diff.addedMods().size());
                if (!diff.changedVersions().isEmpty()) sb.append(" changed=").append(diff.changedVersions().size());
            }
            return Component.literal(sb.toString());
        });
        return 1;
    }

    private static int showAssetsStatus(CommandSourceStack src, OnlineBackupCoordinator coord) {
        var cache = coord.assetCache();
        if (cache == null) {
            src.sendSuccess(() -> Component.literal("[ForkWorld] Mod asset cache not initialized."), false);
            return 0;
        }
        var st = cache.status();
        MutableComponent out = Component.literal(String.format(
                "[ForkWorld] Assets: enabled=%s stale=%s jars=%d names=%d dims=%d entities=%d icons=%d colors=%d custom=%d/%d ",
                st.enabled(), st.stale(), st.jarCount(), st.nameCount(), st.dimensionCount(),
                st.entityCount(), st.iconCount(), st.colorCount(), st.customNameCount(), st.customIconCount()
        )).withStyle(st.stale() ? ChatFormatting.YELLOW : ChatFormatting.GREEN);
        if (st.enabled()) {
            out.append(ChatUi.button("立即扫描", ChatFormatting.AQUA, "/forkworld assets scan",
                    "后台增量扫描 mods/*.jar（未变动模组自动跳过）"));
        }
        src.sendSuccess(() -> out, false);
        return 1;
    }

    private static int runVerify(CommandSourceStack src, OnlineBackupCoordinator coord, String ref) {
        coord.runAsync(src.getServer(), msg -> src.sendSuccess(() -> msg, false), repo -> {
            VerifyReport rep = repo.verify(ref);
            return Component.literal(String.format(
                    "[ForkWorld] Verify %s (%d ms): checked=%d valid=%d corrupt=%d missing=%d (%s raw)",
                    rep.ok() ? "OK" : "FAILED", rep.durationMillis(),
                    rep.checkedBlobs(), rep.validBlobs(), rep.corruptBlobs(), rep.missingBlobs(),
                    BackupResult.humanBytes(rep.totalRawBytesChecked())
            ));
        });
        return 1;
    }
}
