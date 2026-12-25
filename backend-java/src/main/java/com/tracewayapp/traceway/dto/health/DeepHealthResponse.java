package com.tracewayapp.traceway.dto.health;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.health.ClickHouseHealth;
import com.tracewayapp.traceway.models.health.DuckDbStats;
import com.tracewayapp.traceway.services.clientmetrics.HealthStats;
import com.tracewayapp.traceway.services.outbox.Outbox;
import com.tracewayapp.traceway.services.slo.SloHealth;
import com.tracewayapp.traceway.services.synthetics.SyntheticsHealth;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The state of the storage and of the background workers.
 *
 * @param telemetryBackend {@code sqlite}, {@code duckdb} or {@code clickhouse}
 * @param engine           only of DuckDB
 */
public record DeepHealthResponse(boolean chReachable, long chUptimeSec, long partsCount,
        @OmitEmpty List<ClickHouseHealth.TableParts> partsByTable, long activeMerges, double longestMergeSec,
        @OmitEmpty List<ClickHouseHealth.ServerError> errorsRecent, @OmitEmpty long memoryUsageBytes,
        @OmitEmpty long memoryTotalBytes,
        String telemetryBackend, Map<String, Long> droppedRows, long droppedRowsTotal, long insertFailures, long ingestRejected,
        long spanPartitionTimeFallbacks, @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable DuckDbStats engine,
        @JsonInclude(JsonInclude.Include.NON_NULL) Outbox.@Nullable HealthStats outbox,
        @JsonInclude(JsonInclude.Include.NON_NULL) SyntheticsHealth.@Nullable Stats synthetics,
        @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable SloHealth slo,
        @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable HealthStats clientMetrics) {}
