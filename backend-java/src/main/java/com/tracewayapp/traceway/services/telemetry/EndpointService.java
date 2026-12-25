package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.EndpointChartRequest;
import com.tracewayapp.traceway.dto.telemetry.EndpointDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.EndpointListRequest;
import com.tracewayapp.traceway.dto.telemetry.EndpointRequestsRequest;
import com.tracewayapp.traceway.dto.telemetry.EndpointRequestsResponse;
import com.tracewayapp.traceway.dto.telemetry.EndpointResponse;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.dto.telemetry.SuggestionsResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.EndpointChart;
import com.tracewayapp.traceway.models.telemetry.EndpointStats;
import com.tracewayapp.traceway.models.telemetry.EndpointSummary;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.SlowThreshold;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.EndpointReads;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** The requests a project answered, by endpoint and one by one. */
@Service
public class EndpointService {
    private static final Set<String> PERCENTILES = Set.of("p50", "p95", "p99");
    private static final String TOTAL_TIME = "total_time";
    private static final int USUAL_INTERVAL = 5;

    private final EndpointReads endpointReads;
    private final OccurrenceReader occurrenceReader;
    private final SuggestionService suggestionService;

    EndpointService(EndpointReads endpointReads, OccurrenceReader occurrenceReader, SuggestionService suggestionService) {
        this.endpointReads = endpointReads;
        this.occurrenceReader = occurrenceReader;
        this.suggestionService = suggestionService;
    }

    public Page<Endpoint> list(UUID projectId, ListRequest request) {
        try (var _ = Monitoring.startSpan("loading endpoints")) {
            return endpointReads.list(request.window(projectId), request.page(), request.orderBy());
        }
    }

    public Page<EndpointStats> grouped(UUID projectId, EndpointListRequest request) {
        ListRequest list = request.list();
        try (var _ = Monitoring.startSpan("loading grouped endpoints")) {
            return endpointReads.grouped(list.window(projectId), request.filter(), list.page(), list.order());
        }
    }

    public EndpointChart chart(UUID projectId, EndpointChartRequest request) {
        int interval = request.intervalMinutes() < 1 ? USUAL_INTERVAL : request.intervalMinutes();
        String metric = PERCENTILES.contains(request.metricType()) ? request.metricType() : TOTAL_TIME;
        try (var _ = Monitoring.startSpan("loading stacked chart")) {
            return endpointReads.stackedChart(request.period().window(projectId), interval, metric, request.filter());
        }
    }

    /** The requests to one endpoint, and all of them added up. */
    public EndpointRequestsResponse requests(UUID projectId, String endpoint, EndpointRequestsRequest request) {
        ListRequest list = request.list();
        Window window = list.window(projectId);
        Page<Endpoint> found;
        try (var _ = Monitoring.startSpan("loading endpoint instances")) {
            found = endpointReads.ofEndpoint(window, endpoint, list.search(),
                    AttributeFilters.withKeys(request.attributeFilters()), list.page(), list.order());
        }
        PageResponse<EndpointResponse> page = PageResponse.of(found.map(EndpointResponse::of), list.pagination());
        return new EndpointRequestsResponse(page.data(), summary(window, endpoint), page.pagination());
    }

    /** What the requests to an endpoint can be filtered by further. */
    public SuggestionsResponse suggest(UUID projectId, String endpoint, EndpointRequestsRequest request, FilterSuggestion wanted) {
        ListRequest list = request.list();
        return suggestionService.suggest(wanted, list.period(), () -> endpointReads.suggest(list.window(projectId), endpoint,
                list.search(), AttributeFilters.withKeys(request.attributeFilters()), wanted));
    }

    /** Null when it cannot be read, which the list can do without. */
    private @Nullable EndpointSummary summary(Window window, String endpoint) {
        try (var _ = Monitoring.startSpan("loading endpoint stats")) {
            return endpointReads.stats(window, endpoint);
        } catch (TelemetryReadException e) {
            Log.errorOnSpan("failed to load the stats of endpoint " + endpoint, e);
            return null;
        }
    }

    public EndpointDetailResponse get(UUID projectId, UUID id, @Nullable Instant recordedAt) {
        Endpoint endpoint;
        try (var _ = Monitoring.startSpan("loading endpoint")) {
            endpoint = Lookup.near(recordedAt, at -> endpointReads.find(projectId, id, at))
                    .orElseThrow(() -> ApiException.notFound("Endpoint not found"));
        }
        return new EndpointDetailResponse(EndpointResponse.of(endpoint), occurrenceReader.read(
                SpanLookup.under(projectId, endpoint.traceId(), endpoint.spanId(), endpoint.recordedAt())));
    }

    public SlowThreshold slowThreshold(UUID projectId, String endpoint) {
        return endpointReads.slowThreshold(projectId, endpoint).orElse(SlowThreshold.NONE);
    }

    public void setSlowThreshold(UUID projectId, String endpoint, SlowThreshold threshold) {
        endpointReads.setSlowThreshold(projectId, endpoint, threshold.offsetMs(), threshold.reason());
    }
}
