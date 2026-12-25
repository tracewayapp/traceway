package com.tracewayapp.traceway.services.symbolication.cache;

/** @param lastLoadMillis how long the last artifact took to read or build */
public record CacheStats(int entries, long bytes, long evictions, boolean onDisk, long hits, long misses, long failures,
        long notFound, long negativeHits, int negativeEntries, double lastLoadMillis) {}
