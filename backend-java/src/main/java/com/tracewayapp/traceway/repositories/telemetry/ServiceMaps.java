package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.db.StoredRow;
import com.tracewayapp.traceway.models.telemetry.ServiceMap;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Repository;

/**
 * Draws which services called which from their spans. A span that a retried export stored twice counts twice: picking one
 * version of every span would sort the whole range, for numbers people read as "about this many".
 */
@Repository
public class ServiceMaps {
    /** Traces are sampled by three hexadecimal characters of their id. */
    private static final int SAMPLE_STEPS = 4096;
    private static final int ROW_LIMIT = 2000;
    private static final String BUSIEST = " ORDER BY COUNT(*) DESC LIMIT " + ROW_LIMIT;

    /** Only the origin of a URL names the host, and the rest of it would make a group of every request. */
    private static final String ORIGIN = """
            CASE WHEN address != '' OR database_system != '' OR queue_system != '' THEN ''
                WHEN INSTR(SUBSTR(full_url, 9), '/') = 0 THEN full_url
                ELSE SUBSTR(full_url, 1, INSTR(SUBSTR(full_url, 9), '/') + 7) END AS origin""";
    private static final String TARGET = "project_id, service, is_consumer, database_system, database_name, queue_system, queue_name,"
            + " address, peer, origin";

    private final SpanStats spanStats;

    public ServiceMaps(SpanStats spanStats) {
        this.spanStats = spanStats;
    }

    /** How often a service was entered, and how often from nowhere, by how long that took. */
    record Entries(UUID projectId, String service, long durationBucket, long calls, long errors, long roots) {}

    record Connection(UUID fromProject, String fromService, UUID toProject, String toService, Calls calls) {}

    /** What a service called without the other side reporting a span, or a queue it was called by. */
    record Outgoing(UUID projectId, String service, boolean isConsumer, ServiceMapTarget target, Calls calls) {}

    record Calls(long count, long errors, double nanos, String spanId) {}

    /** The map of everything in the scope. Above the budget it is drawn from a sample of whole traces and scaled up. */
    public ServiceMap read(SpanScope scope) {
        return read(scope, spanStats.serviceMapBudget());
    }

    ServiceMap read(SpanScope scope, int budget) {
        if (scope.projectIds().isEmpty()) {
            return new ServiceMap(List.of(), List.of(), 1, false);
        }
        Sql where = scope.where();
        long total = spanStats.list(Sql.of("SELECT COUNT(*) AS total FROM spans_v2 WHERE ").add(where), row -> row.number("total"))
                .getFirst();
        double share = 1;
        if (total > budget) {
            int kept = Math.max(1, (int) ((long) SAMPLE_STEPS * budget / total));
            where.add(" AND SUBSTR(trace_id, 30, 3) < ?", String.format("%03x", kept));
            share = (double) kept / SAMPLE_STEPS;
        }
        return draw(where, share, false);
    }

    /** The map of one trace, with a span for every connection. */
    public ServiceMap ofTrace(SpanScope scope, String traceId) {
        return draw(scope.where(spanStats, List.of(traceId)), 1, true);
    }

    private ServiceMap draw(Sql where, double share, boolean isOneTrace) {
        try (ParallelReads reads = new ParallelReads()) {
            Supplier<List<Entries>> entries = reads.start(() -> entries(where));
            Supplier<List<Connection>> connections = reads.start(() -> connections(where, isOneTrace));
            Supplier<List<Outgoing>> outgoing = reads.start(() -> outgoing(where));
            ServiceMapBuilder map = new ServiceMapBuilder(share, isOneTrace);
            entries.get().forEach(map::add);
            connections.get().forEach(map::add);
            outgoing.get().forEach(map::add);
            return map.build(connections.get().size() == ROW_LIMIT || outgoing.get().size() == ROW_LIMIT);
        }
    }

    private List<Entries> entries(Sql where) {
        return spanStats.list(Sql.of("SELECT project_id, service_name, duration_bucket, COUNT(*) AS calls, SUM(failed) AS errors,"
                + " SUM(is_root) AS roots FROM (SELECT project_id, service_name, CAST(FLOOR(LOG2(CASE WHEN duration < 1 THEN 1"
                + " ELSE duration END) * " + ServiceMapBuilder.BUCKETS_PER_DOUBLING + ") AS BIGINT) AS duration_bucket, "
                + SpanScope.FAILED + " AS failed, CASE WHEN parent_span_id = '' THEN 1 ELSE 0 END AS is_root FROM spans_v2 WHERE ")
                .add(where).add(" AND (" + SpanScope.ENTERS_SERVICE + " OR parent_span_id = '')) entries"
                        + " GROUP BY project_id, service_name, duration_bucket"),
                row -> new Entries(row.uuid("project_id"), row.text("service_name"), row.number("duration_bucket"),
                        row.number("calls"), row.number("errors"), row.number("roots")));
    }

    /**
     * Only a server or consumer span is entered from another service. One trace is small enough to look at every span, which
     * also finds the services that report their entry as a plain span.
     */
    private List<Connection> connections(Sql where, boolean isOneTrace) {
        return spanStats.list(Sql.of("""
                SELECT parents.project_id AS from_project, parents.service AS from_service, children.project_id AS to_project,
                    children.service AS to_service, COUNT(*) AS calls, SUM(children.failed) AS errors,
                    CAST(SUM(children.duration_ns) AS DOUBLE PRECISION) AS nanos, MIN(children.child_id) AS span_id
                FROM (SELECT project_id, trace_id AS parent_trace, span_id AS parent_id, service_name AS service
                    FROM spans_v2 WHERE\s""").add(where).add("""
                ) parents
                JOIN (SELECT project_id, trace_id AS child_trace, parent_span_id AS child_parent, span_id AS child_id,
                    service_name AS service, duration AS duration_ns,\s""").add(SpanScope.FAILED + " AS failed FROM spans_v2 WHERE ")
                .add(where).addIf(!isOneTrace, " AND " + SpanScope.ENTERS_SERVICE).add("""
                 AND parent_span_id != '') children
                    ON parents.parent_trace = children.child_trace AND parents.parent_id = children.child_parent
                WHERE parents.project_id != children.project_id OR parents.service != children.service
                GROUP BY parents.project_id, parents.service, children.project_id, children.service""" + BUSIEST),
                row -> new Connection(row.uuid("from_project"), row.text("from_service"), row.uuid("to_project"),
                        row.text("to_service"), calls(row)));
    }

    /** The ids are compared as one string: with two columns SQLite reads the whole list again for every row. */
    private List<Outgoing> outgoing(Sql where) {
        Sql attributes = Stream.of(
                        attribute("database_system", "db.system.name", "db.system"),
                        attribute("database_name", "db.namespace", "db.name"),
                        attribute("queue_system", "messaging.system"),
                        attribute("queue_name", "messaging.destination.name", "messaging.destination"),
                        attribute("address", "server.address", "net.peer.name", "http.host"),
                        attribute("peer", "peer.service"),
                        attribute("full_url", "url.full", "http.url"))
                .reduce(Sql.of(""), (all, attribute) -> all.add(", ").add(attribute));
        return spanStats.list(Sql.of("SELECT " + TARGET + ", COUNT(*) AS calls, SUM(failed) AS errors,"
                + " CAST(SUM(duration_ns) AS DOUBLE PRECISION) AS nanos, MIN(call_id) AS span_id FROM (SELECT outgoing.*, " + ORIGIN
                + " FROM (SELECT project_id, service_name AS service, span_id AS call_id, duration AS duration_ns,"
                + " CASE WHEN span_kind = 5 THEN 1 ELSE 0 END AS is_consumer, " + SpanScope.FAILED + " AS failed").add(attributes)
                .add(" FROM spans_v2 WHERE ").add(where)
                .add(" AND (span_kind IN (3, 4) OR (span_kind = 5 AND parent_span_id = '')) AND trace_id || span_id NOT IN"
                        + " (SELECT trace_id || parent_span_id FROM spans_v2 WHERE ").add(where)
                .add(" AND " + SpanScope.ENTERS_SERVICE + " AND parent_span_id != '')) outgoing) unanswered GROUP BY " + TARGET
                        + BUSIEST),
                row -> new Outgoing(row.uuid("project_id"), row.text("service"), row.number("is_consumer") == 1,
                        new ServiceMapTarget(row.text("database_system"), row.text("database_name"), row.text("queue_system"),
                                row.text("queue_name"), row.text("address"), row.text("peer"), row.text("origin")),
                        calls(row)));
    }

    /** The first of the attributes a span has. */
    private Sql attribute(String name, String... keys) {
        String values = Stream.of(keys).map(_ -> "NULLIF(" + spanStats.attribute() + ", '')").collect(Collectors.joining(", "));
        return Sql.of("COALESCE(" + values + ", '') AS " + name, (Object[]) keys);
    }

    private static Calls calls(StoredRow row) throws SQLException {
        return new Calls(row.number("calls"), row.number("errors"), row.decimal("nanos"), row.text("span_id"));
    }
}
