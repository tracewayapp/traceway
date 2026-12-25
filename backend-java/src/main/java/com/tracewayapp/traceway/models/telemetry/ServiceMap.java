package com.tracewayapp.traceway.models.telemetry;

import com.fasterxml.jackson.annotation.JsonValue;
import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The services that reported spans, which of them called which, and the databases, queues and hosts they called.
 *
 * @param sampledShare the share of the traces that was read, 1 for all of them
 * @param truncated whether less busy parts of the map are missing
 */
public record ServiceMap(List<Node> nodes, List<Edge> edges, double sampledShare, boolean truncated) {
    public enum Kind {
        SERVICE, DATABASE, QUEUE, HOST;

        @JsonValue
        public String text() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * A service that reported spans, or something a service called that did not.
     *
     * @param projectId the project of a service
     * @param system the database or messaging system of a dependency, such as postgresql or kafka
     * @param roots how many requests started here, with nothing above them
     */
    public record Node(String id, Kind kind, @OmitEmpty @Nullable UUID projectId, String name, @OmitEmpty String system, long calls,
            long errors, long roots, double p95Ms) {}

    /** @param spanId one span of the connection, on the map of a single trace */
    public record Edge(String from, String to, long calls, long errors, double avgMs, @OmitEmpty String spanId) {}
}
