package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.Period;
import com.tracewayapp.traceway.dto.telemetry.SpanChartRequest;
import com.tracewayapp.traceway.dto.telemetry.SpanSearchRequest;
import com.tracewayapp.traceway.dto.telemetry.SpanSearchResponse;
import com.tracewayapp.traceway.dto.telemetry.SpanSelection;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.ChartDistribution;
import com.tracewayapp.traceway.models.telemetry.ChartSeries;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.Span;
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
import com.tracewayapp.traceway.util.Strings;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

/** Searches and charts the spans of a project. */
@Service
public class SpanService {
    /** A search reads every span of the project in the range, and there is no larger table. */
    private static final Duration MAX_RANGE = Duration.ofDays(31).plusMinutes(5);
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final double NANOS_PER_MILLI = 1_000_000;
    private static final double MAX_DURATION_MS = Long.MAX_VALUE / NANOS_PER_MILLI;
    private static final int MAX_KEY_BYTES = 256;

    private final SpanReads spanReads;

    SpanService(SpanReads spanReads) {
        this.spanReads = spanReads;
    }

    public SpanSearchResponse search(UUID projectId, SpanSearchRequest request) {
        SpanSearch search = checked(projectId, request.selection());
        return limited(() -> {
            PageResponse<Span> page = PageResponse.of(find(search, request.orderBy(), request.pagination().toPage()),
                    request.pagination());
            return new SpanSearchResponse(page.data(), page.pagination(), services(search));
        });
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
        SpanSearch search = checked(projectId, request.selection());
        requireKey(request.attribute());
        return new SpanReads.Charted(search, request.attribute());
    }

    private static SpanSearch checked(UUID projectId, SpanSelection selection) {
        Period period = selection.period();
        String traceId = OtelIds.normalize(selection.traceId());
        Integer kind = selection.kind();
        Integer status = selection.status();
        double min = selection.minDurationMs();
        double max = selection.maxDurationMs();
        List<SpanSearch.Attribute> attributes = selection.attributeFilters() == null ? List.of() : selection.attributeFilters();
        require(!period.from().equals(Period.UNSET) && !period.to().equals(Period.UNSET), "A time range is required.");
        require(!period.isReversed(), "The time range ends before it starts.");
        require(Duration.between(period.from(), period.to()).compareTo(MAX_RANGE) <= 0,
                "Span search covers at most 31 days. Narrow the time range.");
        require(traceId.isEmpty() || OtelIds.isTrace(traceId), "A trace ID is 32 hexadecimal characters.");
        require((kind == null || kind >= 0 && kind <= 5) && (status == null || status >= 0 && status <= 2),
                "Unknown span kind or status.");
        require(attributes.size() <= SpanSearch.MAX_ATTRIBUTES, "Too many attribute filters.");
        require(min >= 0 && max >= 0 && min < MAX_DURATION_MS && max < MAX_DURATION_MS,
                "Duration limits must be non-negative and fit within 292 years.");
        require(max == 0 || min <= max, "The maximum duration must be at least the minimum duration.");
        attributes = attributes.stream().filter(attribute -> attribute != null && !attribute.key().isEmpty()).toList();
        for (SpanSearch.Attribute attribute : attributes) {
            requireKey(attribute.key());
            // A ClickHouse map answers '' for a key it lacks: an empty value would match every span without the attribute there.
            require(attribute.exists() || !attribute.value().isEmpty(),
                    "An attribute filter needs a value. To find spans without an attribute, filter on the key not existing.");
        }
        return new SpanSearch(projectId, period.from(), period.to(), selection.serviceName(), selection.name(), traceId, kind,
                status, (long) (min * NANOS_PER_MILLI), (long) (max * NANOS_PER_MILLI), attributes);
    }

    /** The JSON paths of SQLite and DuckDB cannot quote these. */
    private static void requireKey(String key) {
        require(!key.contains("\"") && !key.contains("\\") && Strings.utf8Length(key) <= MAX_KEY_BYTES,
                "Attribute keys cannot contain quotes or backslashes.");
    }

    private static void require(boolean holds, String message) {
        if (!holds) {
            throw ApiException.invalid(message);
        }
    }

    private static TracedSpan span(String name, SpanSearch search) {
        return Monitoring.startSpan(name).set("spans.range_seconds", new Period(search.from(), search.to()).seconds())
                .set("spans.name_filter", !search.name().isEmpty()).set("spans.service_filter", !search.service().isEmpty())
                .set("spans.trace_filter", !search.traceId().isEmpty()).set("spans.kind_filter", search.kind() != null)
                .set("spans.status_filter", search.status() != null)
                .set("spans.duration_filter", search.minDuration() > 0 || search.maxDuration() > 0)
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
