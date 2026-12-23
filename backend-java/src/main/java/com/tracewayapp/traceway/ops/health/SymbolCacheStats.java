package com.tracewayapp.traceway.ops.health;

import com.tracewayapp.traceway.db.Repositories;

/**
 * The state of the source map and symbol cache, reported as {@code traceway.sourcemap.*}. The cache's module registers a
 * {@link Source} in {@code init}. Totals count from the start of the process.
 *
 * @param onDisk whether the entries live in the disk cache, which then reports the {@code disk} metrics too
 */
public record SymbolCacheStats(int entries, long bytes, int negativeEntries, double lastParseMs, int warmupBacklog, long hits,
        long misses, long evictions, long failures, long notFound, long negativeHits, long storeHits, long builds,
        long warmupDropped, boolean onDisk) {
    static final SymbolCacheStats EMPTY = new SymbolCacheStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, false);

    @FunctionalInterface
    public interface Source {
        SymbolCacheStats snapshot();
    }

    public static SymbolCacheStats read() {
        return Repositories.has(Source.class) ? Repositories.get(Source.class).snapshot() : EMPTY;
    }
}
