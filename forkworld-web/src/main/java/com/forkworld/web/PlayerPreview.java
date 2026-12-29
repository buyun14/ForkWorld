package com.forkworld.web;

import java.io.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

/** Read only public preview fields. Never return arbitrary mod NBT to the panel. */
final class PlayerPreview {
    private static final int LIMIT = 16 << 20;
    private static final Set<String> ROOT = Set.of("Dimension", "Pos", "Health", "XpLevel",
            "Inventory", "EnderItems", "RootVehicle", "DataVersion", "XpP", "XpTotal",
            "equipment", "neoforge:attachments", "SelectedItemSlot", "foodLevel", "foodSaturationLevel");
    private static final Set<String> ITEM = Set.of("Slot", "id", "count", "Count", "components");
    private static java.security.MessageDigest sha256() {
        try { return java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private final DataInputStream in;
    private final byte[] bytes;
    record Span(int start, int end, int type) {}
    final Map<String,Span> tags = new HashMap<>();
    final Map<String,List<Span>> items = new HashMap<>();
    Map<String,Object> values;
    private int detailBudget = 512;
    int size() { return bytes.length; }
    private int offset() throws IOException { return bytes.length - in.available(); }
    void copy(OutputStream out, Span span) throws IOException {
        out.write(bytes, span.start, span.end - span.start);
    }

    private int budget = 250000;

    private PlayerPreview(byte[] bytes) {
        this.bytes = bytes;
        in = new DataInputStream(new ByteArrayInputStream(bytes));
    }

    static Map<String,Object> parse(byte[] file) throws IOException {
        return read(file).values;
    }

    static Map<String,Object> position(byte[] file) throws IOException {
        return read(file, Set.of("Dimension", "Pos")).values;
    }

    static PlayerPreview read(byte[] file) throws IOException {
        return read(file, ROOT);
    }

    private static PlayerPreview read(byte[] file, Set<String> fields) throws IOException {
        var reader = open(file);
        reader.values = reader.compound(0, fields);
        if (reader.in.available() != 0) throw new IOException("玩家 NBT 含多余数据");
        return reader;
    }

    private static PlayerPreview open(byte[] file) throws IOException {
        try (var raw = new ByteArrayInputStream(file);
             var stream = file.length > 0 && file[0] == 10 ? raw : new GZIPInputStream(raw)) {
            byte[] bytes = stream.readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) throw new IOException("玩家 NBT 超过 16 MiB");
            var reader = new PlayerPreview(bytes);
            if (reader.in.readUnsignedByte() != 10) throw new IOException("不是玩家 NBT");
            reader.in.readUTF();
            return reader;
        } catch (EOFException e) {
            throw new IOException("玩家 NBT 不完整", e);
        }
    }

    private Map<String,Object> compound(int depth, Set<String> fields) throws IOException {
        var values = new LinkedHashMap<String,Object>();
        for (int type; (type = in.readUnsignedByte()) != 0;) {
            if (--budget < 0) throw new IOException("NBT 字段过多");
            String key = in.readUTF();
            int payload = offset();
            if (!fields.contains(key)) {
                skip(type, depth + 1);
            } else if (type == 10 && key.equals("equipment")) {
                var equipment = new LinkedHashMap<String,Object>();
                children((slot, kind) -> {
                    if (kind == 10 && Set.of("head","chest","legs","feet","offhand","body","saddle").contains(slot))
                        equipment.put(slot, stack());
                    else skip(kind, 2);
                });
                values.put("equipment", equipment);
            } else if (type == 10 && key.equals("neoforge:attachments")) {
                attachments(values);
            } else if (type == 10 && key.equals("components")) {
                values.put(key, components(values));
            } else if (type == 10 && key.equals("RootVehicle")) {
                values.put(key, compound(depth + 1, Set.of("Entity")));
            } else if (type == 10 && key.equals("Entity")) {
                values.put(key, compound(depth + 1, Set.of("id", "Pos", "form", "hull", "kit")));
            } else if (type == 9 && Set.of("Pos", "Inventory", "EnderItems").contains(key)) {
                int kind = in.readUnsignedByte(), count = length();
                boolean pos = key.equals("Pos");
                if (count > (pos ? 3 : 512) || count > 0 && (pos ? kind != 6 : kind != 10))
                    throw new IOException("玩家列表类型或长度异常");
                var list = new ArrayList<>();
                var spans = new ArrayList<Span>();
                if (depth == 0 && !pos) items.put(key, spans);
                for (int i = 0; i < count; i++) {
                    if (pos) list.add(finite(in.readDouble()));
                    else {
                        int start = bytes.length - in.available();
                        var item = compound(depth + 1, ITEM);
                        spans.add(new Span(start, offset(), 10));
                        var digest = sha256();
                        digest.update(bytes, start, bytes.length - in.available() - start);
                        item.put("hash", HexFormat.of().formatHex(digest.digest()));
                        list.add(item);
                    }
                }
                values.put(key, list);
            } else if (type <= 6 || type == 8) {
                Object value = switch (type) {
                    case 1 -> in.readByte();
                    case 2 -> in.readShort();
                    case 3 -> in.readInt();
                    case 4 -> in.readLong();
                    case 5 -> finite(in.readFloat());
                    case 6 -> finite(in.readDouble());
                    default -> in.readUTF();
                };
                if (key.equals("Slot") && value instanceof Byte slot) value = Byte.toUnsignedInt(slot);
                values.put(key, value);
            } else skip(type, depth + 1);
            if (depth == 0 && tags.put(key, new Span(payload, offset(), type)) != null)
                throw new IOException("玩家根字段重复");
        }
        return values;
    }

    @FunctionalInterface
    private interface Field { void read(String key, int type) throws IOException; }

    private void children(Field field) throws IOException {
        for (int type; (type = in.readUnsignedByte()) != 0;) {
            if (--budget < 0) throw new IOException("NBT 字段过多");
            field.read(in.readUTF(), type);
        }
    }

    private void child(String name, int kind, Field field) throws IOException {
        children((key, type) -> {
            if (type == kind && name.equals(key)) field.read(key, type);
            else skip(type, 2);
        });
    }

    private Map<String,Object> stack() throws IOException {
        int start = offset();
        var item = compound(8, ITEM);
        if (!(item.get("id") instanceof String id) || id.isEmpty() || id.equals("minecraft:air")) return Map.of();
        var digest = sha256();
        digest.update(bytes, start, offset() - start);
        item.put("hash", HexFormat.of().formatHex(digest.digest()));
        return item;
    }

    private int remainingSlots = 4096;
    private int compounds(int max) throws IOException {
        int kind = in.readUnsignedByte(), count = length();
        if (count > max || (count > 0 && kind != 10)) throw new IOException("模组槽位类型或长度异常");
        return count;
    }

    private List<Map<String,Object>> stacks() throws IOException {
        var result = new ArrayList<Map<String,Object>>();
        child("stacks", 9, (key, type) -> {
            int count = compounds(Math.min(512, remainingSlots));
            remainingSlots -= count;
            for (int i = 0; i < count; i++) result.add(stack());
        });
        return result;
    }

    private void attachments(Map<String,Object> profile) throws IOException {
        var names = new ArrayList<String>();
        var groups = new TreeMap<String,List<Map<String,Object>>>();
        children((name, type) -> {
            if (names.size() < 64 && name.length() <= 128 && name.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
                names.add(name);
            if (!name.equals("curios:inventory") || type != 10) { skip(type, 2); return; }
            child("Curios", 9, (key, kind) -> {
                for (int n = compounds(128); n > 0; n--) children((slot, tag) -> {
                    if (tag != 10 || !slot.matches("[a-z0-9_.-]{1,64}") || groups.size() >= 256) {
                        skip(tag, 4);
                        return;
                    }
                    children((field, t) -> {
                        if (t == 10 && (field.equals("Stacks") || field.equals("Cosmetics"))) {
                            var items = stacks();
                            if (field.equals("Stacks") || items.stream().anyMatch(i -> !i.isEmpty()))
                                groups.put(slot + (field.equals("Stacks") ? "" : ":cosmetic"), items);
                        } else skip(t, 5);
                    });
                });
                profile.put("curios", groups);
            });
        });
        profile.put("attachments", names);
    }

    // Only follow references from actual player slots, never access logs or arbitrary attachment payloads.
    static List<Map<?,?>> worn(Map<String,Object> profile) {
        var result = new ArrayList<Map<?,?>>();
        if (profile.get("equipment") instanceof Map<?,?> gear)
            for (var item : gear.values()) if (item instanceof Map<?,?> m) result.add(m);
        if (profile.get("curios") instanceof Map<?,?> groups)
            for (var group : groups.values()) if (group instanceof List<?> slots)
                for (var item : slots) if (item instanceof Map<?,?> m) result.add(m);
        return result;
    }

    static Map<String,Object> profile(byte[] file, com.forkworld.core.engine.SnapshotInspector reader, long ref)
            throws IOException {
        var profile = parse(file);
        var items = worn(profile);
        for (String key : List.of("Inventory", "EnderItems"))
            if (profile.get(key) instanceof List<?> list)
                for (var item : list) if (item instanceof Map<?,?> m) items.add(m);
        var ids = new LinkedHashSet<String>();
        for (var item : items)
            if (item.get("storageId") instanceof String id && item.get("id") instanceof String name
                    && name.startsWith("sophisticatedbackpacks:")) ids.add(id);
        if (!ids.isEmpty()) {
            try {
                var storage = reader.backpackStorage(ref);
                if (storage != null) profile.put("backpacks", backpacks(storage, ids));
            } catch (IOException | IllegalArgumentException e) {
                profile.put("storageError", "背包存储读取失败或超出预览限制");
            }
        }
        return profile;
    }

    static Map<String,Object> backpacks(byte[] file, Set<String> ids) throws IOException {
        var storage = open(file);
        var bags = new LinkedHashMap<String,Object>();
        storage.child("data", 10, (a, b) -> storage.child("backpackContents", 10, (c, d) ->
            storage.children((id, type) -> {
                if (type != 10 || !ids.contains(id)) { storage.skip(type, 3); return; }
                var bag = new LinkedHashMap<String,Object>();
                storage.children((key, kind) -> {
                    if (kind == 10 && (key.equals("inventory") || key.equals("upgrades")))
                        bag.put(key, storage.stacks());
                    else storage.skip(kind, 4);
                });
                bags.put(id, bag);
            })));
        return bags;
    }

    // Expose bounded component summaries, never nested container contents or commands.
    private Map<String,Object> components(Map<String,Object> item) throws IOException {
        var values = new LinkedHashMap<String,Object>();
        for (int type; (type = in.readUnsignedByte()) != 0;) {
            String name = in.readUTF();
            int start = offset();
            skip(type, 2);
            if (name.equals("sophisticatedcore:storage_uuid") && type == 11 && offset() - start == 20) {
                var buf = java.nio.ByteBuffer.wrap(bytes, start + 4, 16);
                item.put("storageId", new UUID(buf.getLong(), buf.getLong()).toString());
            }
            if (detailBudget-- > 0 && name.length() <= 128 && name.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") && values.size() < 24) {
                var digest = sha256();
                digest.update(bytes, start, offset() - start);
                String summary = (offset() - start) + " B · " + HexFormat.of().formatHex(digest.digest(), 0, 6);
                if (type == 3 && Set.of("minecraft:damage", "minecraft:max_damage", "minecraft:repair_cost").contains(name))
                    summary = Integer.toString(java.nio.ByteBuffer.wrap(bytes).getInt(start));
                values.put(name, summary);
            }
        }
        return values;
    }

    private static double finite(double n) throws IOException {
        if (!Double.isFinite(n)) throw new IOException("玩家数值异常");
        return n;
    }

    private int length() throws IOException {
        int n = in.readInt();
        if (n < 0) throw new IOException("NBT 长度异常");
        return n;
    }

    private void skip(int type, int depth) throws IOException {
        if (--budget < 0 || depth > 64) throw new IOException("NBT 结构过于复杂");
        switch (type) {
            case 1 -> in.skipNBytes(1);
            case 2 -> in.skipNBytes(2);
            case 3, 5 -> in.skipNBytes(4);
            case 4, 6 -> in.skipNBytes(8);
            case 7, 11, 12 -> in.skipNBytes((long) length() * (type == 7 ? 1 : type == 11 ? 4 : 8));
            case 8 -> in.skipNBytes(in.readUnsignedShort());
            case 9 -> {
                int kind = in.readUnsignedByte();
                for (int n = length(); n > 0; n--) skip(kind, depth + 1);
            }
            case 10 -> {
                for (int child; (child = in.readUnsignedByte()) != 0;) {
                    in.skipNBytes(in.readUnsignedShort());
                    skip(child, depth + 1);
                }
            }
            default -> throw new IOException("未知 NBT 类型");
        }
    }
}
