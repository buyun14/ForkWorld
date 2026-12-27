package com.forkworld.web;

import java.io.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

/** Read only public preview fields. Never return arbitrary mod NBT to the panel. */
final class PlayerPreview {
    private static final int LIMIT = 16 << 20;
    private static final Set<String> ROOT = Set.of("Dimension", "Pos", "Health", "XpLevel",
            "Inventory", "EnderItems", "RootVehicle", "DataVersion", "XpP", "XpTotal");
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
        try (var raw = new ByteArrayInputStream(file);
             var stream = file.length > 0 && file[0] == 10 ? raw : new GZIPInputStream(raw)) {
            byte[] bytes = stream.readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) throw new IOException("玩家 NBT 超过 16 MiB");
            var reader = new PlayerPreview(bytes);
            if (reader.in.readUnsignedByte() != 10) throw new IOException("不是玩家 NBT");
            reader.in.readUTF();
            reader.values = reader.compound(0, fields);
            if (reader.in.available() != 0) throw new IOException("玩家 NBT 含多余数据");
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
            } else if (type == 10 && key.equals("components")) {
                values.put(key, components());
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

    // Expose bounded component summaries, never nested container contents or commands.
    private Map<String,Object> components() throws IOException {
        var values = new LinkedHashMap<String,Object>();
        for (int type; (type = in.readUnsignedByte()) != 0;) {
            String name = in.readUTF();
            int start = offset();
            skip(type, 2);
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
