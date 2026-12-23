package com.tracewayapp.traceway.ops.health;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.clientmetrics.HealthStats;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.ingest.client.ClientMetrics;
import com.tracewayapp.traceway.monitors.engine.SyntheticsHealth;
import com.tracewayapp.traceway.outbox.Outbox;
import com.tracewayapp.traceway.slo.SloHealth;
import com.tracewayapp.traceway.slo.Slos;
import com.tracewayapp.traceway.telemetry.store.IngestCounters;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** {@code GET /api/health/deep}: what operators and the load generator read about storage and the background workers. */
public final class HealthDeepController {
    /** Fields of the parts that a build or a failure leaves out are omitted, as are the ClickHouse readings that are zero. */
    record Response(
            boolean chReachable,
            long chUptimeSec,
            long partsCount,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ClickHouseHealth.TableParts> partsByTable,
            long activeMerges,
            double longestMergeSec,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ClickHouseHealth.ServerError> errorsRecent,
            @JsonInclude(JsonInclude.Include.NON_DEFAULT) long memoryUsageBytes,
            @JsonInclude(JsonInclude.Include.NON_DEFAULT) long memoryTotalBytes,
            String telemetryBackend,
            Map<String, Long> droppedRows,
            long droppedRowsTotal,
            long insertFailures,
            long ingestRejected,
            long spanPartitionTimeFallbacks,
            @JsonInclude(JsonInclude.Include.NON_NULL) DuckDbStats engine,
            @JsonInclude(JsonInclude.Include.NON_NULL) Outbox.HealthStats outbox,
            @JsonInclude(JsonInclude.Include.NON_NULL) SyntheticsHealth.Stats synthetics,
            @JsonInclude(JsonInclude.Include.NON_NULL) SloHealth slo,
            @JsonInclude(JsonInclude.Include.NON_NULL) HealthStats clientMetrics) {}

    private HealthDeepController() {}

    /** 503 only when the configured telemetry store is ClickHouse and it does not answer; the embedded stores cannot be away. */
    public static void get(Ctx c) {
        ClickHouseHealth clickhouse = ClickHouseHealth.read(Db.clickhouse());
        Map<String, Long> dropped = IngestCounters.droppedRows();
        Response response = new Response(clickhouse.reachable(), clickhouse.uptimeSec(), clickhouse.partsCount(),
                clickhouse.partsByTable(), clickhouse.activeMerges(), clickhouse.longestMergeSec(), clickhouse.errorsRecent(),
                clickhouse.memoryUsageBytes(), clickhouse.memoryTotalBytes(), backend(), dropped,
                dropped.values().stream().mapToLong(Long::longValue).sum(), IngestCounters.insertFailures(),
                IngestCounters.ingestRejections(), IngestCounters.spanTimeFallbacks(), DuckDbStats.read(),
                part("outbox", Outbox::healthSnapshot), part("synthetics", () -> SyntheticsHealth.get().snapshot()),
                part("slo", Slos::health), ClientMetrics.pipeline().snapshot());
        c.json(Db.storage() == Storage.PGCH && !clickhouse.reachable() ? 503 : 200, response);
    }

    /** The main database having a bad moment must not fail the whole answer. */
    private static <T> T part(String name, Supplier<T> snapshot) {
        try {
            return snapshot.get();
        } catch (RuntimeException e) {
            Log.error("failed to load " + name + " health", e);
            return null;
        }
    }

    private static String backend() {
        return switch (Db.storage()) {
            case SQLITE -> "sqlite";
            case DUCKDB -> "duckdb";
            case PGCH -> "clickhouse";
        };
    }
}
