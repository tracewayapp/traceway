package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.ingest.registry.MetricRegistryRepository;
import com.tracewayapp.traceway.ingest.registry.RegisteredMetric;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.queries.api.ClientWatch;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.telemetry.read.HistogramReads;
import com.tracewayapp.traceway.telemetry.read.Window;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Metric queries of widgets, the sessions behind bad values, and the registry entry of a metric. */
@Singleton
public final class MetricQueryController {
    private static final long MAX_BODY_BYTES = 256 << 10;
    private static final int EXEMPLARS = 20;

    private final HistogramReads histogramReads;
    private final MetricRegistryRepository metricRegistryRepository;
    private final Db db;
    private final MetricQueries metricQueries;

    @Inject
    MetricQueryController(HistogramReads histogramReads, MetricRegistryRepository metricRegistryRepository, Db db,
            MetricQueries metricQueries) {
        this.histogramReads = histogramReads;
        this.metricRegistryRepository = metricRegistryRepository;
        this.db = db;
        this.metricQueries = metricQueries;
    }

    record ExemplarsRequest(@Required String name, @Required Instant from, @Required Instant to, Map<String, String> tagFilters) {}

    record RegistryRequest(@Required String name, String metricType, String unit, String description) {}

    public void query(Ctx c) {
        c.limitBody(MAX_BODY_BYTES);
        MetricQueryRequest request = Bodies.bind(c, MetricQueryRequest.class, "Invalid request body");
        if (request != null) {
            c.json(200, metricQueries.run(c, AuthContext.projectId(c), request, false));
        }
    }

    /** The sessions behind the worst values of a distribution, so a bad percentile leads to a session that had it. */
    public void exemplars(Ctx c) {
        c.limitBody(MAX_BODY_BYTES);
        ExemplarsRequest req = Bodies.bind(c, ExemplarsRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        MetricQueryRequest.requireRange(req.from, req.to);
        MetricQueryRequest.requireFewFilters(req.tagFilters);
        Window window = new Window(AuthContext.projectId(c), req.from, req.to);
        c.json(200, GoJson.h("exemplars", Failed.to("load exemplars of " + req.name, () -> ClientWatch.reads(c,
                Interruption.untilCanceled(), () -> histogramReads.exemplars(window, req.name,
                        req.tagFilters == null ? Map.of() : req.tagFilters, EXEMPLARS)))));
    }

    public void updateRegistry(Ctx c) {
        RegistryRequest req = Bodies.bind(c, RegistryRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        if (!req.metricType.isEmpty() && !req.metricType.equals("gauge") && !req.metricType.equals("counter")) {
            c.json(400, GoJson.error("metricType must be 'gauge' or 'counter'"));
            return;
        }
        UUID projectId = AuthContext.projectId(c);
        MetricRegistryRepository registry = metricRegistryRepository;
        RegisteredMetric updated = Failed.to("update metric registry", () -> db.transaction(tx -> {
            RegisteredMetric entry = registry.findByProjectAndName(tx, projectId, req.name);
            if (entry == null) {
                return null;
            }
            // A distribution is stored differently from points; its type follows the data.
            boolean retyped = !req.metricType.isEmpty() && !entry.metricType().equals("histogram");
            RegisteredMetric edited = new RegisteredMetric(entry.id(), projectId, entry.name(),
                    retyped ? req.metricType : entry.metricType(), req.unit.isEmpty() ? entry.unit() : req.unit, req.description,
                    entry.createdAt());
            registry.update(tx, edited);
            return edited;
        }));
        if (updated == null) {
            c.json(404, GoJson.error("metric not found in registry"));
        } else {
            c.json(200, updated);
        }
    }
}
