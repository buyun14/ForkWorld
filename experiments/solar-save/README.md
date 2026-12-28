# Unbound 太阳系区块卸载实验 · 2026-12-28

## 结论

在本次固定种子测试中，C2ME 的卸载保存路径额外写入了 3,245 个全空气的生成中间区块。只关闭异步序列化没有改变结果。仅将太阳系的真实 ProtoChunk 转给原版保存入口后，这批额外记录消失。实验定位了路径差异，无法推算生产世界可删除比例。

| 组别 | 地形记录 | 生成中全空气记录 | 非空气方块数 | region 文件分配量 |
|---|---:|---:|---:|---:|
| A · Unbound 基线 | 20 | 0 | 9,317 | 128 KiB |
| B · 加 C2ME，沿用实例配置 | 3,265 | 3,245 | 9,317 | 13,192 KiB |
| C · B 仅关闭 chunkSystem.asyncSerialization | 3,265 | 3,245 | 9,317 | 13,192 KiB |
| D · B 加实验探针 | 20 | 0 | 9,317 | 136 KiB |

B、C 的额外记录分别包含 structure_starts 2,752、biomes 200、terrain 162、initialize_light 131。按 4 KiB 扇区计算共 12.68 MiB。表中分配量取自 Linux tmpfs 的 st_blocks，含区域文件头，不能用来推断机械盘延迟。四组 20 个非空区块的坐标及非空气方块状态摘要一致，SHA-256 为 `9f1dd8a8d5d1db3a2bc0789816e351bb3458fcd4c97e96c433feb1bf0b2745c1`。摘要不覆盖照明、实体、结构引用、容器内容等其他 NBT。

## 环境与路径

- Java 25，MC 26.3，NeoForge 26.3.0.119，GeckoLib 5.5.7，Unbound 0.18.4，C2ME NeoForge 0.4.2-alpha.0.110。未安装 ForkWorld。Unbound JAR SHA-256 为 `a9c208c188285ec3f6d12314c02d037d5c6510bab8a719dd10a5839a1c8625b1`，C2ME 为 `00753aca7152a7d27ab22f9d8d46024273cf4c077428eedcefc6bea29adab38b`。
- C2ME-neoforge 的 26.3 参考分支为 `origin/dev/26.3.0`，检查时顶端为 d3265c8。移植补丁位于 patches/main/0001-Port-to-NeoForge.patch。克隆默认分支为 26.1.2，子模块未初始化。结论以运行 JAR 和实验为准，未把分支顶端当作 110 的构建来源。
- Unbound 的 SpaceChunkMapMixin 注入 ChunkMap.save(ChunkAccess)，检查空气、方块实体、待生成实体和飞船保留条件。测试日志确认混入生效。C2ME 的 ReadFromDisk 在降级卸载阶段调用 asyncSave，直接尝试标记已保存并序列化到写入路径。asyncSerialization 控制序列化方式，无法恢复前述入口。
- D 在 ReadFromDisk.asyncSave 入口只转发太阳系 ProtoChunk，排除 ImposterProtoChunk。调用原版 ChunkMap.save 后跳过本次 C2ME 保存分支。探针只验证路径，不能分离原版自身过滤与 Unbound 检查各自的贡献。记录到至少 3,001 次转发。探针会改变保存线程负担和错误处理，**禁止用于正式存档**。未加入构建。

## 复现实验

使用四个独立的空测试世界。种子 8123461，视距和模拟距离均为 3，pause-when-empty-seconds=-1，sync-chunk-writes=true，3 个可用 CPU，最大堆 3 GiB。仅本地回环监听，不允许玩家进入。D 组的实验源码在 probe 目录，使用 Java 25、NeoForge patched server 和安装库、C2ME 内嵌 rewrites-chunk-system、RxJava 与 reactive-streams 编译，类文件放在 fwsolar 包内。两个配置文件按目录原样打入测试 JAR。

以下每条命令均在新建测试服控制台执行。等待启动完成，先加载以下 82 个区块。A 首次在启动期间发出的指令失败，启动后重发并按已加载集合核对，A 额外做过一次主世界加载再释放。本实验只比较太阳系落盘集合，不比较耗时。

```
execute in unbound:solar_system run forceload add 0 0
execute in unbound:solar_system run forceload add 6144 6144 6207 6207
execute in unbound:solar_system run forceload add 22528 0 22655 127
execute in unbound:solar_system run forceload add 10240 10240
```

等区块可用后设置对照物，确认三条放置成功并出现 EMPTY_LOADED，再移除加载票据。不要在卸载前执行 save-all。

```
execute in unbound:solar_system run setblock 10240 0 10240 minecraft:diamond_block
execute in unbound:solar_system run setblock 10241 0 10240 minecraft:chest
execute in unbound:solar_system run setblock 6160 0 6160 minecraft:gold_block
execute in unbound:solar_system if block 6144 0 6144 minecraft:air run say EMPTY_LOADED
execute in unbound:solar_system run forceload remove all
```

等待卸载和写入稳定，复制各测试世界的 dimensions/unbound/solar_system/region 到独立的 A/round1 至 D/round1。以 `python verify.py <四组所在目录>` 复算。脚本仅用于受信任的小型 zlib 样本，Windows 上不报告 Linux 分配量。

A、B、D 另做回归。重新加载方块坐标 (22576,96)、(6160,6160)、(10240,10240) 所在区块。确认金块、箱子和 (22586,-101,103) 的 unbound:chondrite 存在。移除金块，将第一个区块从 -192 至 191 按每段 96 格分四次填充空气，其中两段分别移除 152 和 188 个方块。确认空气后解除加载，检查磁盘并重新加载。三组都保存了两个 full 空区块，金块和岩石未回生，箱子仍在。未验证真人飞行、货船、区块长期再生成或异常断电。

## 正式实现边界

1. C2ME 负责提供可复用的保存决策扩展点，在提交已保存标记之前调用，保持 POI 刷新、线程约束、错误传播与异步序列化语义。同步路径也需要相同决策。
2. Unbound 负责定义可再生条件，复用同一判定，保留飞船、货船和已变更区块。没有足够证据说明可以省略时正常保存。不要按空气、状态或单扇区直接判删。
3. ForkWorld 负责统计、预览、备份与用户明确选择的历史清理。清理与矿物重置应独立授权。临时兼容桥应单独发布、默认关闭并限制版本，先验证生成边界、重复进出、结构引用以及保存失败重试。
