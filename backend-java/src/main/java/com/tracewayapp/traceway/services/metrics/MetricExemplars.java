package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.dto.metrics.MetricExemplarsRequest;
import com.tracewayapp.traceway.models.telemetry.MetricExemplar;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.query.api.ClientWatch;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.repositories.telemetry.HistogramReads;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.stereotype.Service;

/** The sessions behind the worst values of a distribution, so that a bad percentile leads to a session that had it. */
@Service
public class MetricExemplars {
    private static final int MOST = 20;

    private final HistogramReads histogramReads;

    MetricExemplars(HistogramReads histogramReads) {
        this.histogramReads = histogramReads;
    }

    public List<MetricExemplar> worst(UUID projectId, MetricExemplarsRequest request, BooleanSupplier clientGone) {
        MetricQueryRules.requireRange(request.from(), request.to());
        MetricQueryRules.requireFewFilters(request.tagFilters());
        Window window = new Window(projectId, request.from(), request.to());
        Map<String, String> filters = request.tagFilters() == null ? Map.of() : request.tagFilters();
        return ClientWatch.reads(clientGone, Interruption.untilCanceled(),
                () -> histogramReads.exemplars(window, request.name(), filters, MOST));
    }
}
