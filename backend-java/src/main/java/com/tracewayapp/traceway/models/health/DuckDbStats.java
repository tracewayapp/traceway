package com.tracewayapp.traceway.models.health;

/** What the DuckDB engine holds, on disk and in memory. */
public record DuckDbStats(long dbSizeBytes, long walSizeBytes, long memoryUsedBytes, int readPoolInUse, long readPoolWaitCount,
        long readPoolWaitMs) {}
