package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.telemetry.LogChartRequest;
import com.tracewayapp.traceway.dto.telemetry.LogHistogramRequest;
import com.tracewayapp.traceway.dto.telemetry.LogHistogramResponse;
import com.tracewayapp.traceway.dto.telemetry.LogListRequest;
import com.tracewayapp.traceway.dto.telemetry.LogSelection;
import com.tracewayapp.traceway.dto.telemetry.Period;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.ChartDistribution;
import com.tracewayapp.traceway.models.telemetry.ChartSeries;
import com.tracewayapp.traceway.models.telemetry.ListedLog;
import com.tracewayapp.traceway.models.telemetry.LogLevelCounts;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.TraceProject;
import com.tracewayapp.traceway.models.telemetry.search.LogSearch;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.repositories.telemetry.ChartBinning;
import com.tracewayapp.traceway.repositories.telemetry.Charts;
import com.tracewayapp.traceway.repositories.telemetry.DeadlineExceededException;
import com.tracewayapp.traceway.repositories.telemetry.LogHistogram;
import com.tracewayapp.traceway.repositories.telemetry.LogReads;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.util.Strings;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/** The logs of a project: the list, how many there are over time, and charts of the numbers in their attributes. */
@Service
public class LogService {
    private static final String BODY = "body";
    private static final Set<String> SCOPES = Set.of("resource", "scope", "log");
    private static final int MAX_KEY_BYTES = 256;
    /** Unlike the list, which stops at a page, a chart reads every matching value. */
    private static final Duration CHART_TIMEOUT = Duration.ofSeconds(30);

    private final LogReads logReads;
    private final TraceProjects traceProjects;

    LogService(LogReads logReads, TraceProjects traceProjects) {
        this.logReads = logReads;
        this.traceProjects = traceProjects;
    }

    public Page<ListedLog> list(UUID projectId, int userId, LogListRequest request) {
        LogSelection selection = request.selection();
        requireNoRetired(selection);
        LogSearch search = search(projectId, userId, selection);
        Page.Request page = request.page().toPage();
        try (var _ = span("loading logs", search).set("logs.trace_filter", !selection.traceId().isEmpty())
                .set("logs.body_search", !selection.search().isEmpty() && search.searchType().equals(BODY))
                .set("logs.page", page.number()).set("logs.page_size", page.size())) {
            return logReads.search(search, page, request.order());
        }
    }

    public LogHistogramResponse histogram(UUID projectId, int userId, LogHistogramRequest request) {
        Period period = request.selection().period();
        requireNoRetired(request.selection());
        requireOrdered(period);
        LogSearch search = search(projectId, userId, request.selection());
        long step = step(period, request.maxBuckets());
        List<LogLevelCounts> buckets;
        try (var _ = span("loading log histogram", search).set("logs.histogram_step_seconds", step)) {
            buckets = LogHistogram.lay(period.from(), period.to(), step, logReads.histogram(search, step));
        }
        return new LogHistogramResponse(step, buckets.stream().mapToLong(LogLevelCounts::total).sum(), buckets);
    }

    public ChartSeries series(UUID projectId, int userId, LogChartRequest request) {
        LogSearch.Charted charted = charted(projectId, userId, request);
        long step = step(request.selection().period(), request.maxBuckets());
        return chart(span("charting log attribute", charted.search()).set("logs.chart_step_seconds", step),
                () -> Charts.series(logReads, charted, step));
    }

    public ChartDistribution distribution(UUID projectId, int userId, LogChartRequest request) {
        LogSearch.Charted charted = charted(projectId, userId, request);
        return chart(span("charting log attribute distribution", charted.search()),
                () -> Charts.distribution(logReads, charted, ChartBinning.bins(request.bins()), false));
    }

    private static <T> T chart(TracedSpan span, Supplier<T> chart) {
        try (span) {
            return ReadDeadline.within(CHART_TIMEOUT, chart::get);
        } catch (DeadlineExceededException e) {
            throw new ApiException(HttpStatus.GATEWAY_TIMEOUT.value(),
                    "Charting this attribute took too long. Narrow the time range or add a filter.");
        }
    }

    private LogSearch.Charted charted(UUID projectId, int userId, LogChartRequest request) {
        requireNoRetired(request.selection());
        requireOrdered(request.selection().period());
        String scope = request.attribute().scope();
        String key = request.attribute().key();
        if (!SCOPES.contains(scope)) {
            throw ApiException.invalid("attribute.scope must be resource, scope or log");
        }
        if (key.isEmpty()) {
            throw ApiException.invalid("attribute.key is required");
        }
        if (Strings.utf8Length(key) > MAX_KEY_BYTES) {
            throw ApiException.invalid("attribute.key must be at most " + MAX_KEY_BYTES + " bytes");
        }
        return new LogSearch.Charted(search(projectId, userId, request.selection()), scope, key);
    }

    private LogSearch search(UUID projectId, int userId, LogSelection selection) {
        String traceId = selection.traceId().isEmpty() ? "" : OtelIds.normalize(selection.traceId());
        if (!selection.traceId().isEmpty() && !OtelIds.isTrace(traceId)) {
            throw ApiException.badRequest("invalid traceId");
        }
        String searchType = selection.searchType().isEmpty() ? BODY : selection.searchType();
        if (!selection.search().isEmpty() && searchType.equals(BODY) && !isNarrowed(selection)
                && Duration.between(selection.period().from(), selection.period().to())
                        .compareTo(LogHistogram.UNSCOPED_BODY_SEARCH) > 0) {
            throw ApiException.invalid("Body search over more than 24 hours requires a filter (service, severity, trace, or"
                    + " attribute). Narrow the time range or add a filter to continue.");
        }
        if (selection.wholeTrace() && traceId.isEmpty()) {
            throw ApiException.badRequest("wholeTrace requires a traceId");
        }
        List<UUID> projects = selection.wholeTrace()
                ? traceProjects.readable(userId, projectId).stream().map(TraceProject::id).toList() : List.of(projectId);
        List<LogSearch.Attribute> attributes = selection.attributeFilters() == null ? List.of()
                : selection.attributeFilters().stream()
                        .filter(attribute -> attribute != null && !attribute.key().isEmpty() && !attribute.scope().isEmpty())
                        .toList();
        return new LogSearch(projects, selection.period().from(), selection.period().to(), selection.search(), searchType,
                selection.minSeverity(), selection.serviceName(), traceId, selection.spanId(), selection.scopeName(),
                selection.body(), attributes);
    }

    /** Without another selector a search for text reads every body of the range. */
    private static boolean isNarrowed(LogSelection selection) {
        return selection.minSeverity() > 0 || !selection.serviceName().isEmpty() || !selection.traceId().isEmpty()
                || !selection.spanId().isEmpty() || !selection.scopeName().isEmpty() || !selection.body().isEmpty()
                || selection.attributeFilters() != null && !selection.attributeFilters().isEmpty();
    }

    /** Ignoring them would answer with the logs of every trace. */
    private static void requireNoRetired(LogSelection selection) {
        requireNoRetired("distributedTraceId", selection.distributedTraceId());
        requireNoRetired("excludeTraceId", selection.excludeTraceId());
    }

    private static void requireNoRetired(String name, @Nullable JsonNode value) {
        if (value != null) {
            throw ApiException.badRequest(name + " is no longer supported; use traceId to select one trace");
        }
    }

    private static void requireOrdered(Period period) {
        if (period.isReversed()) {
            throw ApiException.invalid("toDate must not be before fromDate");
        }
    }

    private static long step(Period period, int maxBuckets) {
        return LogHistogram.step(period.from(), period.to(), LogHistogram.buckets(maxBuckets));
    }

    private static TracedSpan span(String name, LogSearch search) {
        return Monitoring.startSpan(name).set("logs.range_seconds", new Period(search.from(), search.to()).seconds())
                .set("logs.attribute_filter_count", search.attributes().size());
    }
}
