package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.TraceSummary;
import com.tracewayapp.traceway.models.telemetry.search.TraceSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Repository;

/** Lists the traces that pass through a set of projects. */
@Repository
public class TraceLists {
    private static final double NANOS_PER_MILLI = 1e6;

    private final SpanStats spanStats;
    private final String started;
    private final String ended;

    public TraceLists(SpanStats spanStats) {
        this.spanStats = spanStats;
        started = "CAST(MIN(" + spanStats.start() + ") AS BIGINT)";
        ended = "CAST(MAX(" + spanStats.end() + ") AS BIGINT)";
    }

    private record Part(String traceId, UUID projectId, String service, long start, long end, long spans, long errors) {}

    private record Ranked(String traceId, UUID projectId, String service, String name, String message) {}

    /** Finds the traces of the page by grouping every span in the scope, then reads what each shows for those alone. */
    public Page<TraceSummary> search(SpanScope scope, TraceSearch search, Page.Request page) {
        if (scope.projectIds().isEmpty()) {
            return new Page<>(List.of(), 0);
        }
        long[] total = {0};
        List<String> traceIds = spanStats.list(Sql.of("SELECT trace_id, COUNT(*) OVER () AS total FROM (")
                .add(matching(scope, search)).add(") traces ORDER BY " + (search.isSlowestFirst() ? "ended - started" : "started")
                        + " DESC, trace_id LIMIT ? OFFSET ?", page.size(), page.offset()), row -> {
                            total[0] = row.number("total");
                            return row.text("trace_id");
                        });
        return new Page<>(traceIds.isEmpty() ? List.of() : described(scope, traceIds), total[0]);
    }

    private Sql matching(SpanScope scope, TraceSearch search) {
        List<Sql> conditions = new ArrayList<>();
        if (search.isAcrossProjects()) {
            conditions.add(Sql.of("MIN(project_id) != MAX(project_id)"));
        }
        if (search.through() != null) {
            conditions.add(any("project_id = ?", search.through()));
        }
        if (!search.service().isEmpty()) {
            conditions.add(any("service_name = ?", search.service()));
        }
        if (!search.text().isEmpty()) {
            conditions.add(any("(" + SpanScope.ENTERS_SERVICE + " OR parent_span_id = '') AND " + spanStats.textContains("name"),
                    search.text()));
        }
        if (search.isFailed() != null) {
            conditions.add(Sql.of(search.isFailed() ? "" : "NOT ").add("(").add(any("status_code = 2")).add(")"));
        }
        if (search.minDuration() > 0) {
            conditions.add(Sql.of(ended + " - " + started + " >= ?", search.minDuration()));
        }
        if (search.maxDuration() > 0) {
            conditions.add(Sql.of(ended + " - " + started + " <= ?", search.maxDuration()));
        }
        Sql matching = Sql.of("SELECT trace_id, " + started + " AS started, " + ended + " AS ended FROM spans_v2 WHERE ")
                .add(search.traceId().isEmpty() ? scope.where() : scope.where(spanStats, List.of(search.traceId())))
                .add(" AND trace_id != '' GROUP BY trace_id");
        for (int i = 0; i < conditions.size(); i++) {
            matching.add(i == 0 ? " HAVING " : " AND ").add(conditions.get(i));
        }
        return matching;
    }

    /** Whether the condition holds for a span of the group. */
    private static Sql any(String condition, Object... values) {
        return Sql.of("MAX(CASE WHEN " + condition + " THEN 1 ELSE 0 END) = 1", values);
    }

    private List<TraceSummary> described(SpanScope scope, List<String> traceIds) {
        Sql where = new SpanScope(scope.projectIds(), scope.from().minus(Window.TRACE), scope.to().plus(Window.TRACE))
                .where(spanStats, traceIds);
        Map<String, List<Part>> parts = spanStats.list(Sql.of("SELECT trace_id, project_id, service_name, " + started
                + " AS started, " + ended + " AS ended, COUNT(*) AS spans, SUM(" + SpanScope.FAILED + ") AS errors FROM spans_v2 WHERE ")
                .add(where).add(" GROUP BY trace_id, project_id, service_name"),
                row -> new Part(row.text("trace_id"), row.uuid("project_id"), row.text("service_name"), row.number("started"),
                        row.number("ended"), row.number("spans"), row.number("errors")))
                .stream().collect(Collectors.groupingBy(Part::traceId));
        Map<String, Ranked> roots = first(where, "CASE WHEN parent_span_id = '' THEN 0 ELSE 1 END, " + spanStats.start());
        // The last failure to start is closest to the cause.
        Map<String, Ranked> failures = first(Sql.of("").add(where).add(" AND status_code = 2"),
                "CASE WHEN status_message = '' THEN 1 ELSE 0 END, " + spanStats.start() + " DESC");
        return traceIds.stream().filter(traceId -> parts.containsKey(traceId) && roots.containsKey(traceId))
                .map(traceId -> summary(roots.get(traceId), failures.get(traceId), parts.get(traceId))).toList();
    }

    /** The first span of every trace in the order given. */
    private Map<String, Ranked> first(Sql where, String order) {
        return spanStats.list(Sql.of("SELECT trace_id, project_id, service_name, name, status_message FROM (SELECT trace_id, project_id,"
                + " service_name, name, status_message, ROW_NUMBER() OVER (PARTITION BY trace_id ORDER BY " + order
                + ", span_id) AS position_in_trace FROM spans_v2 WHERE ").add(where).add(") ranked WHERE position_in_trace = 1"),
                row -> new Ranked(row.text("trace_id"), row.uuid("project_id"), row.text("service_name"), row.text("name"),
                        row.text("status_message")))
                .stream().collect(Collectors.toMap(Ranked::traceId, Function.identity()));
    }

    private static TraceSummary summary(Ranked root, Ranked failure, List<Part> parts) {
        long start = parts.stream().mapToLong(Part::start).min().orElseThrow();
        long end = parts.stream().mapToLong(Part::end).max().orElseThrow();
        List<TraceSummary.Part> shown = parts.stream()
                .sorted(Comparator.comparingLong(Part::start).thenComparing(Part::end, Comparator.reverseOrder())
                        .thenComparing(Part::service))
                .map(part -> new TraceSummary.Part(part.projectId(), part.service(), (part.start() - start) / NANOS_PER_MILLI,
                        (part.end() - start) / NANOS_PER_MILLI, part.spans(), part.errors())).toList();
        return new TraceSummary(root.traceId(), SpanTimes.toInstant(start), (end - start) / NANOS_PER_MILLI, root.name(),
                root.projectId(), parts.stream().mapToLong(Part::spans).sum(), failure == null ? null
                        : new TraceSummary.Failure(failure.projectId(), failure.service(),
                                failure.message().isEmpty() ? failure.name() : failure.message()), shown);
    }
}
