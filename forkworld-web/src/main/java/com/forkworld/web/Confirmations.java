package com.forkworld.web;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/** The token selects one immutable operation, never a new client-supplied rectangle. */
public final class Confirmations<T> {
    private record Entry<T>(String action, long expires, T request) {}
    private final Map<String, Entry<T>> entries = new HashMap<>();
    private final SecureRandom random = new SecureRandom();

    public synchronized String issue(String action, long expires, T request) {
        long now = System.currentTimeMillis();
        entries.values().removeIf(entry -> entry.expires <= now);
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        String token = HexFormat.of().formatHex(bytes);
        entries.put(token, new Entry<>(action, expires, request));
        return token;
    }

    public synchronized T consume(String token, String expected) {
        var entry = entries.remove(token.trim());
        if (entry == null || entry.expires <= System.currentTimeMillis()
                || (expected != null && !entry.action.equals(expected))) {
            throw new IllegalArgumentException("确认已过期、已使用或操作类型不匹配，请重新预览");
        }
        return entry.request;
    }
}
