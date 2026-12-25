package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.telemetry.LogChartRequest;
import com.tracewayapp.traceway.dto.telemetry.LogHistogramRequest;
import com.tracewayapp.traceway.dto.telemetry.LogHistogramResponse;
import com.tracewayapp.traceway.dto.telemetry.LogListRequest;
import com.tracewayapp.traceway.dto.telemetry.LogSelection;
import com.tracewayapp.traceway.dto.telemetry.Period;
import com.tracewayapp.traceway.dto.telemetry.SuggestionsResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.ChartDistribution;
import com.tracewayapp.traceway.models.telemetry.ChartSeries;
import com.tracewayapp.traceway.models.telemetry.ListedLog;
import com.tracewayapp.traceway.models.telemetry.LogLevelCounts;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.TraceProject;
import com.tracewayapp.traceway.models.telemetry.search.FieldOperator;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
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
    private static final Set<String> SCOPES = Set.of("resource", "scope", "log");
    private static final int MAX_KEY_BYTES = 256;
    /** Unlike the list, which stops at a page, a chart reads every matching value. */
    private static final Duration CHART_TIMEOUT = Duration.ofSeconds(30);

    private final LogReads logReads;
    private final TraceProjects traceProjects;
    private final SuggestionService suggestionService;

    LogService(LogReads logReads, TraceProjects traceProjects, SuggestionService suggestionService) {
        this.logReads = logReads;
        this.traceProjects = traceProjects;
        this.suggestionService = suggestionService;
    }

    public Page<ListedLog> list(UUID projectId, int userId, LogListRequest request) {
        LogSelection selection = request.selection();
        requireNoRetired(selection);
        LogSearch search = search(projectId, userId, selection);
        Page.Request page = request.page().toPage();
        try (var _ = span("loading logs", search).set("logs.trace_filter", !selection.traceId().isEmpty())
                .set("logs.body_search", !selection.search().isEmpty() && search.searchType().equals(LogSearches.BODY))
                .set("logs.page", page.number()).set("logs.page_size", page.size())) {
            return logReads.search(search, page, request.order());
        }
    }

    /** What the logs of the list can be filtered by further. */
    public SuggestionsResponse suggest(UUID projectId, int userId, LogSelection selection, FilterSuggestion wanted) {
        requireNoRetired(selection);
        LogSearch search = search(projectId, userId, selection);
        return suggestionService.suggest(wanted, selection.period(), () -> logReads.suggest(search, wanted));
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
        if (selection.wholeTrace() && FieldOperator.of(selection.traceIdOp()).filter(FieldOperator.IS_NOT::equals).isPresent()) {
            throw LogSearches.invalidOperator();
        }
        LogSearch search = LogSearches.of(List.of(projectId), selection);
        if (!selection.wholeTrace()) {
            return search;
        }
        if (search.traceId().isEmpty()) {
            throw ApiException.badRequest("wholeTrace requires a traceId");
        }
        return search.in(traceProjects.readable(userId, projectId).stream().map(TraceProject::id).toList());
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
