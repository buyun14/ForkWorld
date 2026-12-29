# ForkWorld

> **面向 Minecraft 26.3（NeoForge / Java 25）的区块级内容寻址（CAS）增量备份、世界版本控制、Web 可视化差异地图与热区块回滚系统。**

ForkWorld 将 Minecraft 世界视为可版本化的空间数据库：基于 **SQLite WAL + SHA-256 + Zstd** 对**解压后的区块数据**进行内容去重，原生适配 MC 26.3 新版世界目录结构与 **C2ME** 异步区块 I/O，同时支持脱离 Minecraft 独立运行的离线 CLI 与内嵌 Web 管理面板。

---

## 核心特性

- **0.5.0 · [真实地形与快照对比](WORKSPACE.md#真实地形预览)** 五级缩放、Y 高度切片、双版本卷帘对比和独立变更图层。地表按内容跨快照复用，服务重启后仍可读取磁盘缓存。

- **0.6.0 · [玩家数据与模组环境](WORKSPACE.md)** 查看玩家位置轨迹、装备、Curios 饰品和精妙背包内容，对比物品组件、选择性恢复背包和末影箱槽位、经验及位置，核对快照和运行环境的模组版本。

- **0.4.1 · [增量备份与保留策略](CHANGELOG.md)** 清理历史快照时保留有效扫描缓存。自动回收默认复用 SQLite 空闲页，设置 `backup.compactAfterAutoPrune = true` 可恢复自动增量收缩。

- **0.4.0 · [桌面工作区](WORKSPACE.md)** 支持跨页任务跟踪、时间线预览、双版本地图、独立选择恢复来源和部分恢复。

- **0.3.0-beta.1 · [Atlas 区域策略](ATLAS.md)**：在现有总览和真实地形图上标记保护区、清理候选区，按维度保存玩家放置与破坏记录。可比较两个快照，生成经过筛选的独立世界副本。定时导出默认关闭，原始备份仍包含所有区块。

- **区块级 CAS 归一化去重**：解析 `.mca` 与外部 `.mcc`（支持 GZip / Zlib / None / LZ4），对解压后的完整区块字节流计算 SHA-256 并以 Zstd 压缩入库——彻底消除扇区重排、头部时间戳变更与 `.mca`/`.mcc` 迁移带来的去重失效。
- **MC 26.3 & C2ME 原生兼容**：
  - 自适应识别 MC 26.3 `dimensions/<ns>/<path>/{region,entities,poi}`、`players/`、`streamsreflowing/` 及任意模组数据文件（同时兼容 1.21 布局）。
  - Mixin 注入统一汇聚点 `RegionFile.write` / `RegionFile.clear`，在 C2ME `rewrites-chunkio` 绕过 `RegionFileStorage.write` 的情况下仍可 100% 捕获脏区块写入。
  - `MinimalNbtReader` 原生支持 MC 26.3 紧凑型 `block_states.palette` 格式（无属性 section 直接存 `TAG_STRING` 列表、有属性 section 方块名键为 `""`），兼顾 1.21 `"Name"`。
- **Git 式 DAG 版本控制与强标识**：
  - 支持 `branch` 分支、周期 `Checkpoint` 物化、`tag` 保护标签、`diff`、64 位 SHA-256 **根内容指纹（`contentHash`）**、热点坐标摘要、模组环境指纹差异告警、安全父快照删除与可达性 GC。
  - 内置借鉴 Proxmox Backup Server / PrimeBackup 的 **GFS 分级保留策略**（`keepLatest` / `keepHourly` / `keepDaily` / `keepWeekly`，永久保护分支头与带标签快照）。
- **纯服务端可用 & 富文本聊天栏 UI**：客户端**无需安装**即可进服；OP 在聊天栏即可获得可点击按钮（`[备份]` `[列表]` `[校验]` `[复制Web链接]` `[确认执行]` 等）及鼠标 Hover 详情卡片。
- **内嵌 Web 管理面板与双层差异地图**（JDK 25 内置 `HttpServer`，零 CDN / 零框架依赖）：
  - 默认仅监听 `127.0.0.1:8765` + 随机 Bearer Token（支持 Cookie 会话自动保持）。
  - **Layer 1 宏观网格**按维度显示已生成区块、体积热力图和 A→B 差异图层。
  - **Layer 2 真实俯视地形**按需生成 256×256 PNG，每像素对应 1、2、4、8 或 16 个方块。支持 `Shift+拖拽` 框选、单区块历史和分屏对比。Y 高度上限只影响预览，恢复仍以完整区块为单位。
- **热区块回滚 & 删区重置**：
  - **未加载区块**：经 `ChunkMap.write` 直接覆写或清空（兼容 C2ME），重置后玩家下次进入自动按种子重生。
  - **已加载区块**：安全疏散受影响玩家至出生点 → 通过 `SerializableChunkData.parse` 原地热替换 `LevelChunkSection` 与 `BlockEntity`、重算高度图并广播 `ClientboundLevelChunkWithLightPacket`；已加载区块的重置自动进入 `pending_ops` 队列在停服保存时执行。
  - 支持可开关的 `hotOpAutoBackup` 自动保护快照与 60 秒两步确认 Token。
- **v0.2.1 线上实战优化**：
  - **非阻塞保存屏障**：主线程执行 `saveEverything(true, false, true)` 后立即恢复 `autoSave`，将等待 C2ME 磁盘同步移至后台 Worker 线程，显著消除定时备份导致的 `Can't keep up!` 掉刻。
  - **SQLite WAL 自动截断**：启用 `PRAGMA journal_size_limit = 16 MiB` 与每次提交后 `PRAGMA wal_checkpoint(TRUNCATE)`，避免 `-wal` 文件长期膨胀占盘。
  - **最后一名玩家下线补备**：新增 `backupOnLastPlayerLeave = true`，确保尾段游玩进度及时落库。
  - 修复定时备份日志中的重复 `[ForkWorld]` 前缀。

---

## 实测基准（432 MiB 真实模组服务器世界）

- **世界规模**：`432 MiB`（200 个 `.mca`、63,624 个区块、609 个普通文件，解压后原始数据 `1.64 GiB`，覆盖主世界 / 下界 / `unbound:moon`）
- **基线快照**：37–39s 完成；唯一 Blob 压缩后 **`263.22 MiB`（15.7%）**，单文件仓库 **`367.13 MiB`**（小于原存档 15%）
- **增量快照（真实游玩 30 分钟后）**：5–11s 完成，跳过 162–174/200+ 个 `.mca`，探索新区域仅新增 `6–41 MiB`
- **无损恢复校验**：`609` 个普通文件 + `63,624` 个区块解压 NBT **100% 逐字节零误差**
- **Web 地图性能**：`/api/map/chunks` 返回主世界 `40,506` 个区块 JSON（1.1 MB）耗时 **264 ms**
- **C2ME 在线热回滚**：对强加载区块实测放置钻石块 → 备份 → 热回滚，钻石块在内存中被即时还原

---

## 快速部署

1. 停服后将 `forkworld-<version>-neoforge-26.3.jar` 放入服务器 `mods/` 目录并启动（无需前置 Mod，客户端免装）。
2. 可选：在 `user_jvm_args.txt` 中添加 `--enable-native-access=ALL-UNNAMED` 以消除 Java 25 原生库警告。
3. 配置文件：`config/forkworld-local.toml`（修改后重启生效）。
4. 访问 Web 面板（推荐 SSH 端口转发）：
   ```bash
   ssh -L 8765:127.0.0.1:8765 <user>@<server>
   ```
   然后打开 `/forkworld web token` 输出的链接。

---

## 常用指令（OP Level 3+）

```text
/forkworld status                          # 状态与快捷按钮
/forkworld backup [备注]                   # 在线一致性增量快照
/forkworld backup full [备注]              # 强制全量扫描快照
/forkworld list [条数|分支]                # 快照列表（含根指纹/大小/区块数/标签）
/forkworld tag list | add <名> <ref> [备注] | remove <名>
/forkworld branch list | create <分支> [源快照] | switch <分支>
/forkworld diff <refA> <refB>              # 维度与模组差异对比
/forkworld export <ref> [输出目录名]       # 安全导出为独立世界目录
/forkworld retain                          # 执行 GFS 轮转并回收孤立对象
/forkworld verify [ref]                    # SHA-256 完整性巡检
/forkworld gc                              # 清理孤立 Blob
/forkworld assets status|scan [full]       # 查看或刷新名称、图标和地形色板
/forkworld web [status|start|stop|token]   # 内嵌 Web 服务控制
/forkworld chunk history [x z]             # 单区块历史变更
/forkworld chunk restore <ref> <x1> <z1> [x2 z2]
/forkworld chunk reset <x1> <z1> [x2 z2]
/forkworld confirm <token>                 # 二次确认热操作
```

---

## 离线 CLI 与 Web（无需启动 Minecraft）

```bash
# 离线备份
java --enable-native-access=ALL-UNNAMED -jar forkworld-cli-0.6.0-all.jar \
  backup --world /path/to/world --repo /path/to/repository.db --branch main --message "cold-backup"

# 离线恢复
java --enable-native-access=ALL-UNNAMED -jar forkworld-cli-0.6.0-all.jar \
  restore --repo /path/to/repository.db 1 --out /path/to/restored-world

# 离线打开 Web 可视化地图
java --enable-native-access=ALL-UNNAMED -jar forkworld-cli-0.6.0-all.jar \
  web --repo /path/to/repository.db --host 127.0.0.1 --port 8765
```

---

## 模块结构与构建

```text
ForkWorld/
├── forkworld-core/       # 纯 Java 25 核心存储引擎（SQLite CAS / Anvil / NBT 渲染 / GFS）
├── forkworld-web/        # 嵌入式 HTTP API 与零 CDN HTML5 Canvas 前端
├── forkworld-cli/        # 独立离线 CLI 与可执行 fat JAR
└── forkworld-neoforge/   # NeoForge 26.3.0.119 服务端 Mod（JarJar 单包分发）
```

要求 **JDK 25**：

```bash
./gradlew :forkworld-core:check :forkworld-web:check :forkworld-cli:build :forkworld-neoforge:build
```

产物位于：
- `forkworld-neoforge/build/libs/forkworld-<version>.jar`
- `forkworld-cli/build/libs/forkworld-cli-<version>-all.jar`

## License

[MIT](LICENSE)
