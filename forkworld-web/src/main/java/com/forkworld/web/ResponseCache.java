package com.forkworld.web;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/** Completed responses are bounded separately from temporary in-flight work. */
final class ResponseCache {
    @FunctionalInterface interface Loader { byte[] load() throws IOException; }
    private final Map<Object, CompletableFuture<byte[]>> pending = new ConcurrentHashMap<>();
    private final LinkedHashMap<Object, byte[]> ready = new LinkedHashMap<>(32, .75f, true);
    private long budget, bytes, hits, misses, joined;

    synchronized void configure(long limit) {
        budget = limit;
        clear();
    }

    synchronized void clear() {
        ready.clear();
        bytes = 0;
    }

    synchronized Map<String, Long> stats() {
        return Map.of("bytes", bytes, "hits", hits, "misses", misses, "joined", joined);
    }

    byte[] get(Object key, Loader loader) throws IOException {
        var mine = new CompletableFuture<byte[]>();
        CompletableFuture<byte[]> other;
        synchronized (this) {
            byte[] cached = ready.get(key);
            if (cached != null) {
                hits++;
                return cached;
            }
            other = pending.putIfAbsent(key, mine);
            if (other == null) misses++;
            else joined++;
        }
        if (other != null) {
            try {
                return other.join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof IOException io) throw io;
                if (e.getCause() instanceof RuntimeException re) throw re;
                throw e;
            }
        }
        try {
            byte[] result = loader.load();
            synchronized (this) {
                if (result.length <= budget && budget > 0) {
                    while (bytes + result.length > budget || ready.size() >= 512)
                        bytes -= ready.pollFirstEntry().getValue().length;
                    ready.put(key, result);
                    bytes += result.length;
                }
            }
            mine.complete(result);
            return result;
        } catch (IOException | RuntimeException | Error e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            pending.remove(key, mine);
        }
    }
}
