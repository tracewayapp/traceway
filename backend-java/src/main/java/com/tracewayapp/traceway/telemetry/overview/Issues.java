package com.tracewayapp.traceway.telemetry.overview;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads.Group;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.Window;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * One page of the issues of every project. Each project contributes as many as the page reaches, in the requested order, so
 * the page is the one a single combined project would have.
 */
final class Issues {
    private static final Set<String> SORTED_BY = Set.of("last_seen", "first_seen", "count");
    private static final String ASCENDING = "_asc";

    record Row(@JsonUnwrapped Group issue, UUID projectId, String projectName) {
        private Row withTrend(List<ExceptionReads.TrendPoint> trend) {
            return new Row(issue.withTrend(trend), projectId, projectName);
        }
    }

    private final ExceptionReads exceptionReads;
    private final Instant from;
    private final Instant to;
    private final ExceptionReads.Search search;
    private final Page.Request page;
    private final String orderBy;
    private final Partial partial;

    Issues(ExceptionReads exceptionReads, Instant from, Instant to, ExceptionReads.Search search, Page.Request page,
            String orderBy, Partial partial) {
        this.exceptionReads = exceptionReads;
        this.from = from;
        this.to = to;
        this.search = search;
        this.page = page;
        this.orderBy = SORTED_BY.contains(field(orderBy)) ? orderBy : "last_seen";
        this.partial = partial;
    }

    private static String field(String orderBy) {
        return orderBy.endsWith(ASCENDING) ? orderBy.substring(0, orderBy.length() - ASCENDING.length()) : orderBy;
    }

    Page<Row> of(List<OverviewProject> projects) {
        List<Row> candidates = new ArrayList<>();
        long total = 0;
        for (OverviewProject project : projects) {
            Page<Group> found = partial.read("org overview issues: project " + project.id(),
                    "issues of project " + project.id(), new Page<>(List.of(), 0),
                    () -> exceptionReads.grouped(new Window(project.id(), from, to), search,
                            new Page.Request(1, (int) page.number() * page.size()), orderBy));
            total += found.total();
            if (found.rows() != null) {
                found.rows().forEach(issue -> candidates.add(new Row(issue, project.id(), project.name())));
            }
        }
        return new Page<>(withTrends(candidates.stream().sorted(order(orderBy)).skip(page.offset()).limit(page.size()).toList()),
                total);
    }

    /** Ties go by hash as in the store, so that pages neither repeat nor lose an issue. */
    static Comparator<Row> order(String orderBy) {
        Comparator<Row> order = switch (field(orderBy)) {
            case "count" -> Comparator.comparingLong(row -> row.issue.count());
            case "first_seen" -> Comparator.comparing(row -> row.issue.firstSeen());
            default -> Comparator.comparing(row -> row.issue.lastSeen());
        };
        return (orderBy.endsWith(ASCENDING) ? order : order.reversed())
                .thenComparing(row -> row.issue.exceptionHash()).thenComparing(row -> row.projectId.toString());
    }

    private List<Row> withTrends(List<Row> rows) {
        Instant now = Instant.now();
        Map<UUID, Map<String, List<ExceptionReads.TrendPoint>>> trends = new HashMap<>();
        rows.stream().collect(Collectors.groupingBy(Row::projectId, Collectors.mapping(row -> row.issue.exceptionHash(),
                Collectors.toList()))).forEach((project, hashes) -> trends.put(project, partial.read(
                        "org overview issue trends: project " + project, "issue trends of project " + project, Map.of(),
                        () -> exceptionReads.hourlyTrends(
                                new Window(project, now.minus(Duration.ofHours(24)), now), hashes))));
        return rows.stream().map(row -> row.withTrend(
                trends.get(row.projectId).getOrDefault(row.issue.exceptionHash(), List.of()))).toList();
    }
}
