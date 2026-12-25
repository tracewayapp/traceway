package com.tracewayapp.traceway.dto.loki;

/** @param execTime in seconds */
public record LokiStatsSummary(long bytesProcessedPerSecond, long linesProcessedPerSecond, long totalBytesProcessed,
        long totalLinesProcessed, double execTime, int totalEntriesReturned) {}
