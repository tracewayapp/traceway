package com.tracewayapp.traceway.ops.health;

/**
 * The state of the source map and symbol cache, reported as {@code traceway.sourcemap.*}. Totals count from the start of the process.
 *
 * @param onDisk whether the entries live in the disk cache, which then reports the {@code disk} metrics too
 */
public record SymbolCacheStats(int entries, long bytes, int negativeEntries, double lastParseMs, int warmupBacklog, long hits,
        long misses, long evictions, long failures, long notFound, long negativeHits, long storeHits, long builds,
        long warmupDropped, boolean onDisk) {
    @FunctionalInterface
    public interface Source {
        SymbolCacheStats snapshot();
    }

}
