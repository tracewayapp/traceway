package com.tracewayapp.traceway.services.overview;

import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.overview.OverviewLogHistogramRequest;
import com.tracewayapp.traceway.dto.overview.OverviewLogHistogramResponse;
import com.tracewayapp.traceway.dto.overview.OverviewLogsRequest;
import com.tracewayapp.traceway.dto.overview.OverviewServiceMapRequest;
import com.tracewayapp.traceway.dto.overview.OverviewTracesRequest;
import com.tracewayapp.traceway.dto.telemetry.LogSelection;
import com.tracewayapp.traceway.dto.telemetry.Period;
import com.tracewayapp.traceway.dto.telemetry.SuggestionsResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.ListedLog;
import com.tracewayapp.traceway.models.telemetry.LogLevelCounts;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.ServiceMap;
import com.tracewayapp.traceway.models.telemetry.TraceSummary;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.LogSearch;
import com.tracewayapp.traceway.models.telemetry.search.TraceSearch;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.repositories.telemetry.DeadlineExceededException;
import com.tracewayapp.traceway.repositories.telemetry.LogHistogram;
import com.tracewayapp.traceway.repositories.telemetry.LogReads;
import com.tracewayapp.traceway.repositories.telemetry.ParallelReads;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.repositories.telemetry.ServiceMaps;
import com.tracewayapp.traceway.repositories.telemetry.SpanReads;
import com.tracewayapp.traceway.repositories.telemetry.SpanScope;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import com.tracewayapp.traceway.repositories.telemetry.TraceLists;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.services.telemetry.DurationLimits;
import com.tracewayapp.traceway.services.telemetry.LogSearches;
import com.tracewayapp.traceway.services.telemetry.SpanSearches;
import com.tracewayapp.traceway.services.telemetry.SuggestionService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * The logs, traces and service map of an organization: what the pages of a project show, read across all of its projects or
 * the ones a request names. Must not run in a transaction, which would hold the main database for these reads.
 */
@Service
public class ExploreService {
    private static final Duration TIMEOUT = Duration.ofSeconds(25);
    /** A page is found by sorting everything before it, so pages do not go on forever. */
    private static final int MAX_ROWS = 10_000;
    private static final String ALL = "all";
    private static final String FAILED = "error";
    private static final String SLOWEST = "duration";

    private final ProjectRepository projectRepository;
    private final LogReads logReads;
    private final TraceLists traceLists;
    private final ServiceMaps serviceMaps;
    private final SpanReads spanReads;
    private final SuggestionService suggestionService;

    ExploreService(ProjectRepository projectRepository, LogReads logReads, TraceLists traceLists, ServiceMaps serviceMaps,
            SpanReads spanReads, SuggestionService suggestionService) {
        this.projectRepository = projectRepository;
        this.logReads = logReads;
        this.traceLists = traceLists;
        this.serviceMaps = serviceMaps;
        this.spanReads = spanReads;
        this.suggestionService = suggestionService;
    }

    public PageResponse<ListedLog> logs(int organizationId, OverviewLogsRequest request) {
        LogSearch search = search(organizationId, request);
        Page<ListedLog> found = search.projectIds().isEmpty() ? new Page<>(List.of(), 0)
                : read("searching organization logs", () -> logReads.search(search, request.pagination().toPage(), request.order()));
        return response(found, request.pagination());
    }

    /** What the logs of the list can be filtered by further. */
    public SuggestionsResponse suggest(int organizationId, OverviewLogsRequest request, FilterSuggestion wanted) {
        LogSearch search = search(organizationId, request);
        return suggestionService.suggest(wanted, request.selection().period(),
                () -> search.projectIds().isEmpty() ? List.of() : logReads.suggest(search, wanted));
    }

    private LogSearch search(int organizationId, OverviewLogsRequest request) {
        requirePage(request.pagination());
        return search(chosen(projects(organizationId), request.projectIds()), request.selection());
    }

    private static LogSearch search(List<UUID> projects, LogSelection selection) {
        requireRange(selection.period(), "The end of the range must not be before its start");
        return LogSearches.of(projects, selection);
    }

    /** The counts are of every project whatever the selection, since they label the buttons that select one. */
    public OverviewLogHistogramResponse histogram(int organizationId, OverviewLogHistogramRequest request) {
        List<UUID> projects = projects(organizationId);
        LogSearch search = search(chosen(projects, request.projectIds()), request.selection());
        long step = LogHistogram.step(search.from(), search.to(), LogHistogram.buckets(request.maxBuckets()));
        if (projects.isEmpty()) {
            return histogram(search, step, List.of(), Map.of());
        }
        return read("charting organization logs", () -> {
            try (ParallelReads reads = new ParallelReads()) {
                Supplier<List<LogHistogram.Counted>> levels = reads.start(() -> logReads.histogram(search, step));
                Supplier<Map<UUID, Long>> counts = reads.start(() -> logReads.countByProject(search.in(projects)));
                return histogram(search, step, levels.get(), counts.get());
            }
        });
    }

    private static OverviewLogHistogramResponse histogram(LogSearch search, long step, List<LogHistogram.Counted> levels,
            Map<UUID, Long> projectCounts) {
        List<LogLevelCounts> buckets = LogHistogram.lay(search.from(), search.to(), step, levels);
        return new OverviewLogHistogramResponse(step, buckets.stream().mapToLong(LogLevelCounts::total).sum(), buckets,
                projectCounts);
    }

    public PageResponse<TraceSummary> traces(int organizationId, OverviewTracesRequest request) {
        TraceSearch search = search(request);
        requireSpanRange(request.period());
        requirePage(request.pagination());
        List<UUID> projects = chosen(projects(organizationId), request.projectIds());
        if (search.through() != null && !projects.contains(search.through())) {
            throw unknownProject();
        }
        return response(read("listing organization traces",
                () -> traceLists.search(scope(projects, request.period()), search, request.pagination().toPage())),
                request.pagination());
    }

    private static TraceSearch search(OverviewTracesRequest request) {
        String status = request.status();
        requireOneOf(request.scope(), "Unknown scope.", "across", ALL);
        requireOneOf(status, "Unknown status.", "ok", FAILED);
        requireOneOf(request.orderBy(), "Unknown order.", "started", SLOWEST);
        String traceId = SpanSearches.optionalTraceId(request.traceId());
        DurationLimits durations = DurationLimits.ofMillis(request.minDurationMs(), request.maxDurationMs());
        return new TraceSearch(!request.scope().equals(ALL), request.throughProjectId(), request.search(), request.serviceName(),
                traceId, status.isEmpty() ? null : status.equals(FAILED), durations.min(), durations.max(),
                request.orderBy().equals(SLOWEST));
    }

    private static void requireOneOf(String value, String refusal, String first, String second) {
        if (!value.isEmpty() && !value.equals(first) && !value.equals(second)) {
            throw ApiException.invalid(refusal);
        }
    }

    public ServiceMap serviceMap(int organizationId, OverviewServiceMapRequest request) {
        requireSpanRange(request.period());
        List<UUID> projects = chosen(projects(organizationId), request.projectIds());
        return read("drawing organization service map", () -> serviceMaps.read(scope(projects, request.period())));
    }

    private static SpanScope scope(List<UUID> projects, Period period) {
        return new SpanScope(projects, period.from(), period.to());
    }

    private List<UUID> projects(int organizationId) {
        return OverviewProject.of(projectRepository, organizationId).stream().map(OverviewProject::id).toList();
    }

    /** The projects a request names, or all of them. */
    private static List<UUID> chosen(List<UUID> projects, @Nullable List<UUID> requested) {
        if (requested == null || requested.isEmpty()) {
            return projects;
        }
        if (!projects.containsAll(requested)) {
            throw unknownProject();
        }
        return projects.stream().filter(requested::contains).toList();
    }

    private static ApiException unknownProject() {
        return ApiException.invalid("One of the projects does not belong to this organization.");
    }

    private static void requireSpanRange(Period period) {
        requireRange(period, "A time range is required.");
        if (Duration.between(period.from(), period.to()).compareTo(SpanSearches.MAX_RANGE) > 0) {
            throw ApiException.invalid("The time range covers at most 31 days.");
        }
    }

    private static void requireRange(Period period, String missing) {
        if (period.from().equals(Period.UNSET) || period.to().equals(Period.UNSET)) {
            throw ApiException.invalid(missing);
        }
        OverviewRange.requireOrder(period.from(), period.to());
    }

    private static void requirePage(PageRequest page) {
        if (page.page() > MAX_ROWS / page.pageSize()) {
            throw ApiException.invalid("Only the first " + MAX_ROWS
                    + " rows can be paged; narrow the time range or add a filter");
        }
    }

    private static <T> PageResponse<T> response(Page<T> found, PageRequest page) {
        List<T> rows = found.rows() == null ? List.of() : found.rows();
        PageResponse.PageInfo info = PageResponse.of(rows, page, found.total()).pagination();
        return new PageResponse<>(rows, new PageResponse.PageInfo(info.page(), info.pageSize(), info.total(),
                Math.min(info.totalPages(), MAX_ROWS / page.pageSize())));
    }

    private <T> T read(String span, Supplier<T> read) {
        try (TracedSpan _ = Monitoring.startSpan(span)) {
            return ReadDeadline.within(TIMEOUT, read::get);
        } catch (DeadlineExceededException e) {
            throw tooSlow();
        } catch (TelemetryReadException e) {
            throw spanReads.isReadLimit(e) ? tooSlow() : e;
        }
    }

    private static ApiException tooSlow() {
        return ApiException.invalid("This took too long to read. Narrow the time range or add a filter.");
    }
}
