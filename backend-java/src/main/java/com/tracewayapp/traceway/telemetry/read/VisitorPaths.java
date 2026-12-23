package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The routes sessions moved through, as the nodes and links of a Sankey diagram, or the attributes to filter them by
 * ({@code shared/visitor_paths.go}).
 *
 * @param suggestions null unless they were asked for; nodes and links are null when they were
 */
public record VisitorPaths(int sessions, List<Node> nodes, List<Link> links, List<String> suggestions) {
    static final int READ_LIMIT = 200_000;
    public static final int MAX_FILTERS = 16;
    static final String EVENT_NAME = "event.name";

    /** {@code kind} is route, other for the routes past the largest of a step, or exit. */
    public record Node(int step, String kind, @OmitEmpty String route, int sessions) {}

    /** {@code source} and {@code target} are positions in the nodes. */
    public record Link(int source, int target, int sessions) {}

    /** Attribute keys when {@code key} is empty, else the values of that key that contain the lower-case {@code search}. */
    public record Suggest(String key, String search) {}

    /** The range holds more events than one read may load. */
    public static final class TooMuchDataException extends RuntimeException {
        TooMuchDataException() {
            super("too many visitor path events in the selected period");
        }
    }

    /**
     * @param maxSteps how many routes of a session count, {@link Integer#MAX_VALUE} for all
     * @param suggest  null for the paths themselves
     */
    public record Query(UUID projectId, Instant from, Instant to, List<AttributeFilter> filters, int maxSteps, Suggest suggest) {
        boolean needsAttributes() {
            return suggest != null || filters.stream().anyMatch(filter -> !filter.key().equals(EVENT_NAME));
        }

        /**
         * The rows, besides page views and the ends of sessions, that filters and suggestions are read from. Only those inside
         * the range count.
         */
        Sql filterRows() {
            return filterRows(Sql.of("?", from));
        }

        /** @param start {@code from} as the store compares it */
        Sql filterRows(Sql start) {
            if (needsAttributes()) {
                return Sql.of(" OR timestamp >= ").add(start);
            }
            if (filters.isEmpty()) {
                return Sql.of("");
            }
            if (filters.stream().anyMatch(AttributeFilter::contains)) {
                return Sql.of(" OR (timestamp >= ").add(start).add(" AND event_name <> '')");
            }
            return Sql.of(" OR (timestamp >= ").add(start).add(" AND event_name IN ")
                    .addIn(filters.stream().map(AttributeFilter::value).toList()).add(")");
        }
    }
}
