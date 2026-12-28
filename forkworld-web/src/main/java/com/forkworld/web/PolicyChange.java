package com.forkworld.web;

import com.forkworld.core.model.BackupPolicy;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

record PolicyChange(BackupPolicy expected, BackupPolicy next) {
    static PolicyChange parse(String json) {
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            if (root.size() == 2) return new PolicyChange(read(root.getAsJsonObject("expected")),
                    read(root.getAsJsonObject("next")));
        } catch (IllegalArgumentException invalid) {
            throw invalid;
        } catch (RuntimeException malformed) {
            throw new IllegalArgumentException("备份策略格式错误");
        }
        throw new IllegalArgumentException("必须同时提供原策略和新策略");
    }

    private static BackupPolicy read(JsonObject p) {
        if (p == null || p.size() != 11) throw new IllegalArgumentException("请提交完整策略");
        return new BackupPolicy(
                flag(p, "scheduled"),
                number(p, "intervalMinutes"),
                flag(p, "onlyOnline"),
                flag(p, "lastLeave"),
                flag(p, "idleMaintenance"),
                number(p, "batchLimit"),
                flag(p, "leanCapture"),
                number(p, "latest"),
                number(p, "hourly"),
                number(p, "daily"),
                number(p, "weekly"));
    }

    private static boolean flag(JsonObject p, String k) {
        var value = p.getAsJsonPrimitive(k);
        if (value == null || !value.isBoolean()) throw new IllegalArgumentException("开关无效 " + k);
        return value.getAsBoolean();
    }

    private static int number(JsonObject p, String k) {
        var value = p.getAsJsonPrimitive(k);
        if (value == null || !value.isNumber() || !value.getAsString().matches("[0-9]{1,4}"))
            throw new IllegalArgumentException("整数无效 " + k);
        return value.getAsInt();
    }
}
