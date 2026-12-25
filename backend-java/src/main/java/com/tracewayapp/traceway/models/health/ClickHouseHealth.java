package com.tracewayapp.traceway.models.health;

import java.util.List;

/** What ClickHouse says about itself. A reading that failed is zero or empty. */
public record ClickHouseHealth(boolean reachable, long uptimeSec, List<TableParts> partsByTable, long activeMerges,
        double longestMergeSec, List<ServerError> errorsRecent, long memoryUsageBytes, long memoryTotalBytes) {
    /** On another telemetry store, or while the server does not answer. */
    public static final ClickHouseHealth NONE = new ClickHouseHealth(false, 0, List.of(), 0, 0, List.of(), 0, 0);

    public record TableParts(String table, long parts) {}

    public record ServerError(String name, long value, String lastErrorTime) {}

    public long partsCount() {
        return partsByTable.stream().mapToLong(TableParts::parts).sum();
    }
}
