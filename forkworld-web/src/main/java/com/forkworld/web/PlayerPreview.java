package com.forkworld.web;

import java.io.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

/** Read only public preview fields. Never return arbitrary mod NBT to the panel. */
final class PlayerPreview {
    private static final int LIMIT = 16 << 20;
    private static final Set<String> ROOT = Set.of("Dimension", "Pos", "Health", "XpLevel",
            "Inventory", "EnderItems", "RootVehicle", "DataVersion");
    private static final Set<String> ITEM = Set.of("Slot", "id", "count", "Count");
    private static java.security.MessageDigest sha256() {
        try { return java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private final DataInputStream in;
    private final byte[] bytes;
    private int budget = 250000;

    private PlayerPreview(byte[] bytes) {
        this.bytes = bytes;
        in = new DataInputStream(new ByteArrayInputStream(bytes));
    }

    static Map<String,Object> parse(byte[] file) throws IOException {
        try (var raw = new ByteArrayInputStream(file);
             var stream = file.length > 0 && file[0] == 10 ? raw : new GZIPInputStream(raw)) {
            byte[] bytes = stream.readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) throw new IOException("玩家 NBT 超过 16 MiB");
            var reader = new PlayerPreview(bytes);
            if (reader.in.readUnsignedByte() != 10) throw new IOException("不是玩家 NBT");
            reader.in.readUTF();
            return reader.compound(0, ROOT);
        } catch (EOFException e) {
            throw new IOException("玩家 NBT 不完整", e);
        }
    }

    private Map<String,Object> compound(int depth, Set<String> fields) throws IOException {
        var values = new LinkedHashMap<String,Object>();
        for (int type; (type = in.readUnsignedByte()) != 0;) {
            String key = in.readUTF();
            if (!fields.contains(key)) {
                skip(type, depth + 1);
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
                for (int i = 0; i < count; i++) {
                    if (pos) list.add(finite(in.readDouble()));
                    else {
                        int start = bytes.length - in.available();
                        var item = compound(depth + 1, ITEM);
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
                values.put(key, value);
            } else skip(type, depth + 1);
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
