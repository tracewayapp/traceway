package com.tracewayapp.traceway.dto.overview;

import com.tracewayapp.traceway.models.telemetry.TimePoint;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A server of a project. Percentages and rates are null when nothing reported them.
 *
 * @param trend the CPU usage over time
 * @param telemetrySource {@code otel} for a collector on the host, {@code sdk} for a process that reports about itself
 * @param dashboardId the host dashboard the project shows, or null
 */
public record ServerResponse(String serverName, UUID projectId, String projectName, @Nullable Double cpuPct,
        @Nullable Double memoryPct, @Nullable Double diskPct, @Nullable Double networkRxBps, @Nullable Double networkTxBps,
        Instant lastReportedAt, List<TimePoint> trend, String telemetrySource, @Nullable Integer dashboardId, String hostName,
        String hostId, String hostArch, String osType, String osDescription, String cloudProvider, String cloudRegion,
        String k8sClusterName, String k8sNodeName) {}
