# ForkWorld Atlas · 离线区块规划预览

适用于 Java 25 和 ForkWorld 0.2.1 的现代 dimensions 目录。使用离线 CLI 的 all.jar，无需替换服务器 Mod。以下命令在隔离目录执行，示例假设已把构建产物命名为 ForkWorld-Atlas-preview.jar。

## 操作

1. 选取同一世界、同一分支上出发前和返航后的两个快照。使用 SQLite 在线备份生成仓库副本，不能在活跃写入期间只复制 db 主文件。CLI 打开仓库会进行初始化和恢复检查，只给它副本。
2. 生成 HTML，浏览器本地打开。地图仅包含目标快照中存在的地形，每格 16 × 16 方块。默认主世界，可指定 --dimension unbound:moon。
3. 滚轮缩放，拖动平移。选择「保护」后框选基地、交通线、降落点、机器和多方块结构，给边缘留缓冲。选择「清理」后框选要排除的橙色候选。轻点可选单格。保护优先，最多 512 个矩形。下载计划保存标记，重新载入可继续编辑。坐标为区块坐标，包含两端。
4. 导出到不存在的新目录。结果仅供隔离测试。命令失败时丢弃不完整副本，重新选择新目录。完整恢复可从同一仓库再次导出到另一空目录。

```sh
sqlite3 -readonly /path/to/forkworld/repository.db ".backup copy.db"
java -jar ForkWorld-Atlas-preview.jar atlas --repo copy.db --from 16 --to 17 --out map.html
java -jar ForkWorld-Atlas-preview.jar trim-copy --repo copy.db --from 16 --to 17 --plan plan-17.json --out trimmed-world
java -jar ForkWorld-Atlas-preview.jar restore --repo copy.db 17 --out full-world
```

## 判断依据

按维度和区块坐标匹配两次快照。计划绑定两个快照 UUID 和维度。导出时重算资格，忽略客户端统计。仅支持在基线已有地形的维度上操作。

| 图例 | 判断 | 可排除 |
| --- | --- | --- |
| 灰 | 地形 NBT 哈希相同 | 否 |
| 蓝 | 地形哈希变化，各层 Y 对应的 block_states 编码相同 | 否 |
| 紫 | block_states 编码变化，可能是方块、属性或调色板顺序变化 | 否 |
| 绿 | 基线没有该地形，但目标存在实体、POI、非零居住时间、方块实体或缺失必要字段 | 否 |
| 橙 | 基线没有该地形，目标居住时间为零、方块实体列表为空，无实体和 POI 槽位 | 仅手动选中 |
| 粉 | 无法可靠读取 | 否 |

蓝色仍可能包括库存、计划刻、光照和模组数据变化。水流可能改变方块属性。所有原始数据照常备份。未对变化作无损等价以外的自动忽略。

橙色可能有普通方块建筑、传送点或模组全局引用。低居住时间无法证明没人建设。矩形内保留的绿色区块可能形成孤岛。副本下次加载缺失位置会按当时环境生成，跨界结构、资源和地貌可能出现接缝。测试时保持种子、模组、配置与原世界一致，核查边界和关联机器。切勿将历史快照直接覆盖现服。定时重置、在线删除、资源刷新和自动跳过备份尚未启用。
