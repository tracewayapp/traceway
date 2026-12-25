package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.Period;
import com.tracewayapp.traceway.dto.telemetry.SpanChartRequest;
import com.tracewayapp.traceway.dto.telemetry.SpanSearchRequest;
import com.tracewayapp.traceway.dto.telemetry.SpanSearchResponse;
import com.tracewayapp.traceway.dto.telemetry.SpanSelection;
import com.tracewayapp.traceway.dto.telemetry.SuggestionsResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.ChartDistribution;
import com.tracewayapp.traceway.models.telemetry.ChartSeries;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.Span;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.SpanField;
import com.tracewayapp.traceway.models.telemetry.search.SpanSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.repositories.telemetry.ChartBinning;
import com.tracewayapp.traceway.repositories.telemetry.Charts;
import com.tracewayapp.traceway.repositories.telemetry.DeadlineExceededException;
import com.tracewayapp.traceway.repositories.telemetry.LogHistogram;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.repositories.telemetry.SpanReads;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

/** Searches and charts the spans of a project. */
@Service
public class SpanService {
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private final SpanReads spanReads;
    private final SuggestionService suggestionService;

    SpanService(SpanReads spanReads, SuggestionService suggestionService) {
        this.spanReads = spanReads;
        this.suggestionService = suggestionService;
    }

    public SpanSearchResponse search(UUID projectId, SpanSearchRequest request) {
        SpanSearch search = SpanSearches.of(projectId, request.selection());
        return limited(() -> {
            PageResponse<Span> page = PageResponse.of(find(search, request.orderBy(), request.pagination().toPage()),
                    request.pagination());
            return new SpanSearchResponse(page.data(), page.pagination(), services(search));
        });
    }

    /** What the spans of the search can be filtered by further. */
    public SuggestionsResponse suggest(UUID projectId, SpanSelection selection, FilterSuggestion wanted) {
        SpanSearch search = SpanSearches.of(projectId, selection);
        return suggestionService.suggest(wanted, selection.period(), () -> spanReads.suggest(search, wanted));
    }

    private Page<Span> find(SpanSearch search, String orderBy, Page.Request page) {
        TracedSpan span = span("searching spans", search).set("spans.order_by", orderBy).set("spans.page", page.number())
                .set("spans.page_size", page.size());
        return within(span, () -> {
            Page<Span> found = spanReads.search(search, orderBy, page);
            span.set("spans.total", found.total());
            return found;
        });
    }

    /** Only fills a menu, so the spans are answered without it when it fails. */
    private List<String> services(SpanSearch search) {
        try {
            return spanReads.services(new Window(search.projectId(), search.from(), search.to()));
        } catch (DeadlineExceededException e) {
            return List.of();
        } catch (TelemetryReadException e) {
            if (!spanReads.isReadLimit(e)) {
                Log.errorOnSpan("failed to load the services of a span search", e);
            }
            return List.of();
        }
    }

    public ChartSeries series(UUID projectId, SpanChartRequest request) {
        SpanReads.Charted charted = charted(projectId, request);
        Period period = request.selection().period();
        long step = LogHistogram.step(period.from(), period.to(), LogHistogram.buckets(request.maxBuckets()));
        TracedSpan span = span("charting spans", charted).set("spans.chart_step_seconds", step);
        return limited(() -> within(span, () -> Charts.series(spanReads, charted, step)));
    }

    public ChartDistribution distribution(UUID projectId, SpanChartRequest request) {
        SpanReads.Charted charted = charted(projectId, request);
        TracedSpan span = span("charting span distribution", charted);
        return limited(() -> within(span, () ->
                Charts.distribution(spanReads, charted, ChartBinning.bins(request.bins()), request.attribute().isEmpty())));
    }

    private SpanReads.Charted charted(UUID projectId, SpanChartRequest request) {
        SpanSearch search = SpanSearches.of(projectId, request.selection());
        SpanSearches.requireKey(request.attribute());
        return new SpanReads.Charted(search, request.attribute());
    }

    private static TracedSpan span(String name, SpanSearch search) {
        return Monitoring.startSpan(name).set("spans.range_seconds", new Period(search.from(), search.to()).seconds())
                .set("spans.name_filter", !search.name().isEmpty()).set("spans.service_filter", search.isNarrowedBy(SpanField.SERVICE))
                .set("spans.trace_filter", !search.traceId().isEmpty() || search.isNarrowedBy(SpanField.TRACE))
                .set("spans.kind_filter", search.isNarrowedBy(SpanField.KIND))
                .set("spans.status_filter", search.isNarrowedBy(SpanField.STATUS))
                .set("spans.duration_filter", search.minDuration() > 0 || search.maxDuration() > 0)
                .set("spans.field_filter_count", search.fields().size())
                .set("spans.attribute_filter_count", search.attributes().size());
    }

    private static TracedSpan span(String name, SpanReads.Charted charted) {
        return span(name, charted.search()).set("spans.chart_attribute", !charted.attribute().isEmpty());
    }

    /** Runs the reads of a search within its time, or answers that it took too long. */
    private static <T> T limited(Supplier<T> reads) {
        try {
            return ReadDeadline.within(TIMEOUT, reads::get);
        } catch (DeadlineExceededException e) {
            throw ApiException.invalid("The search took too long. Narrow the time range or add a filter.");
        }
    }

    /** One step of {@link #limited}; the limits of the store count as the deadline. */
    private <T> T within(TracedSpan span, Supplier<T> read) {
        try (span) {
            try {
                return read.get();
            } catch (DeadlineExceededException e) {
                span.set("spans.read_limit_hit", true);
                throw e;
            } catch (TelemetryReadException e) {
                boolean limit = spanReads.isReadLimit(e);
                span.set("spans.read_limit_hit", limit);
                throw limit ? new DeadlineExceededException(e) : e;
            }
        }
    }
}
