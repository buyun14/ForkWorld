package com.forkworld.web;

import java.io.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;

/** Splice named payloads only. Unknown mod tags and unselected item compounds stay byte-identical. */
final class PlayerPatch {
    record Selection(List<Integer> inventory, List<Integer> ender, boolean allEnder, boolean xp, boolean position) {}
    record Result(byte[] data, List<String> changes) {}
    private static final int MAX = 16 << 20;

    static Result merge(byte[] current, byte[] source, Selection choice) throws IOException {
        var now = PlayerPreview.read(current);
        var old = PlayerPreview.read(source);
        if (!(now.values.get("DataVersion") instanceof Integer version) || !version.equals(old.values.get("DataVersion")))
            throw new IllegalArgumentException("玩家数据版本缺失或不同，不能直接恢复");
        var edits = new TreeMap<Integer,byte[]>();
        var changes = new ArrayList<String>();
        if (choice.xp) {
            replace(now, old, edits, "XpLevel", 3);
            replace(now, old, edits, "XpP", 5);
            replace(now, old, edits, "XpTotal", 3);
            changes.add("经验（等级 / 进度 / 总量） " + xp(now) + " → " + xp(old));
        }
        if (choice.position) {
            if (now.tags.containsKey("RootVehicle") || old.tags.containsKey("RootVehicle"))
                throw new IllegalArgumentException("存在乘坐实体，不能单独恢复位置");
            for (var p : List.of(now, old))
                if (!(p.values.get("Pos") instanceof List<?> pos) || pos.size() != 3)
                    throw new IllegalArgumentException("位置数据异常");
            replace(now, old, edits, "Dimension", 8);
            replace(now, old, edits, "Pos", 9);
            changes.add("位置 " + location(now) + " → " + location(old));
        }
        slots(now, old, edits, "Inventory", choice.inventory, false, changes);
        slots(now, old, edits, "EnderItems", choice.ender, choice.allEnder, changes);
        if (edits.isEmpty()) throw new IllegalArgumentException("请选择有变化的恢复项");
        var compressed = new ByteArrayOutputStream();
        try (var out = new GZIPOutputStream(compressed)) {
            int cursor = 0, size = 0;
            for (var entry : edits.entrySet()) {
                int start = entry.getKey();
                var tag = now.tags.values().stream().filter(s -> s.start() == start).findFirst().orElseThrow();
                size += start - cursor + entry.getValue().length;
                if (size > MAX) throw new IOException("合并结果超限");
                now.copy(out, new PlayerPreview.Span(cursor, start, 0));
                out.write(entry.getValue());
                cursor = tag.end();
            }
            now.copy(out, new PlayerPreview.Span(cursor, now.size(), 0));
        }
        byte[] result = compressed.toByteArray();
        if (result.length > 8 << 20) throw new IOException("合并文件超过 8 MiB");
        PlayerPreview.parse(result);
        return new Result(result, changes);
    }

    private static String xp(PlayerPreview p) {
        return p.values.get("XpLevel") + " / " + String.format(Locale.ROOT, "%.1f%%", (double) p.values.get("XpP") * 100) + " / " + p.values.get("XpTotal");
    }

    private static String location(PlayerPreview p) {
        return p.values.get("Dimension") + " " + p.values.get("Pos");
    }

    private static void replace(PlayerPreview a, PlayerPreview b, Map<Integer,byte[]> edits, String key, int type)
            throws IOException {
        var x = a.tags.get(key);
        var y = b.tags.get(key);
        if (x == null || y == null || x.type() != type || y.type() != type)
            throw new IllegalArgumentException("字段不存在或类型不兼容 " + key);
        if (!Objects.equals(a.values.get(key), b.values.get(key))) {
            var out = new ByteArrayOutputStream();
            b.copy(out, y);
            edits.put(x.start(), out.toByteArray());
        }
    }

    private record Stack(PlayerPreview file, PlayerPreview.Span span, Map<?,?> value) {
        String label() {
            Object count = value.containsKey("count") ? value.get("count") : value.get("Count");
            return value.get("id") + " × " + (count == null ? 1 : count) + " [" + value.get("hash").toString().substring(0,8) + "]";
        }
    }

    private static Map<Integer,Stack> stacks(PlayerPreview p, String key) {
        var out = new LinkedHashMap<Integer,Stack>();
        if (!(p.values.get(key) instanceof List<?> list)) throw new IllegalArgumentException("缺少 " + key);
        for (int i = 0; i < list.size(); i++) {
            var item = (Map<?,?>) list.get(i);
            if (!(item.get("Slot") instanceof Number slot) || !(item.get("id") instanceof String)
                    || out.put(slot.intValue(), new Stack(p, p.items.get(key).get(i), item)) != null)
                throw new IllegalArgumentException("物品槽位缺失或重复");
        }
        return out;
    }

    private static void slots(PlayerPreview now, PlayerPreview old, Map<Integer,byte[]> edits, String key,
                              List<Integer> selected, boolean all, List<String> changes) throws IOException {
        if (!all && (selected == null || selected.isEmpty())) return;
        var target = stacks(now, key);
        var source = stacks(old, key);
        var slots = new TreeSet<Integer>();
        if (all) {
            slots.addAll(target.keySet());
            slots.addAll(source.keySet());
        } else slots.addAll(selected);
        boolean changed = false;
        for (int slot : slots) {
            var a = target.get(slot);
            var b = source.get(slot);
            if (!all && b == null) throw new IllegalArgumentException("来源槽位为空");
            if (a != null && b != null && a.value.get("hash").equals(b.value.get("hash"))) continue;
            changes.add((key.equals("Inventory") ? "背包 " : "末影箱 ") + slot + "　" +
                    (a == null ? "空" : a.label()) + " → " + (b == null ? "清空" : b.label()));
            if (b != null) {
                if (PlayerPreview.worn(now.values).stream().anyMatch(i -> b.value.get("id").equals(i.get("id"))))
                    changes.add("⚠ 当前装备或饰品栏已有同 ID 物品，请核对是否已转移");
                if (b.value.containsKey("storageId"))
                    changes.add("⚠ 仅恢复背包物品及存储引用，不回滚独立背包内容，可能与已有背包共享存储");
                for (String container : List.of("Inventory", "EnderItems")) {
                    if (!(now.values.get(container) instanceof List<?> entries)) continue;
                    var matches = entries.stream().map(entry -> (Map<?,?>) entry)
                            .filter(item -> b.value.get("id").equals(item.get("id")))
                            .map(item -> item.get("Slot")).filter(Objects::nonNull)
                            .filter(index -> !container.equals(key) || !slots.contains(index))
                            .limit(6).toList();
                    if (!matches.isEmpty()) changes.add("⚠ " + (container.equals("Inventory") ? "背包" : "末影箱")
                            + " 槽位 " + matches + " 已有同 ID 物品，请核对是否已转移");
                }
            }
            if (b == null) target.remove(slot);
            else target.put(slot, b);
            changed = true;
        }
        if (!changed) return;
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeByte(10);
        out.writeInt(target.size());
        for (var stack : target.values()) stack.file.copy(out, stack.span);
        edits.put(now.tags.get(key).start(), bytes.toByteArray());
    }
}
