package com.tracewayapp.traceway.queries;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.metrics.MetricDiscoveryController;
import com.tracewayapp.traceway.metrics.MetricQueryController;
import com.tracewayapp.traceway.metrics.MetricsController;
import com.tracewayapp.traceway.metrics.SavedFilterController;
import com.tracewayapp.traceway.middleware.ApiErrors;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.queries.api.LokiApi;
import com.tracewayapp.traceway.queries.api.PrometheusApi;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.List;

/**
 * The queries domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
@Singleton
public final class QueriesModule implements Module {
    private final AppAuth appAuth;
    private final Access access;
    private final MetricQueryController metricQueryController;
    private final MetricDiscoveryController metricDiscoveryController;
    private final Transactional transactional;
    private final SavedFilterController savedFilterController;
    private final MetricsController metricsController;
    private final PrometheusApi prometheusApi;
    private final LokiApi lokiApi;

    @Inject
    QueriesModule(AppAuth appAuth, Access access, MetricQueryController metricQueryController,
            MetricDiscoveryController metricDiscoveryController, Transactional transactional,
            SavedFilterController savedFilterController, MetricsController metricsController, PrometheusApi prometheusApi,
            LokiApi lokiApi) {
        this.appAuth = appAuth;
        this.access = access;
        this.metricQueryController = metricQueryController;
        this.metricDiscoveryController = metricDiscoveryController;
        this.transactional = transactional;
        this.savedFilterController = savedFilterController;
        this.metricsController = metricsController;
        this.prometheusApi = prometheusApi;
        this.lokiApi = lokiApi;
    }

    @Override
    public String name() {
        return "queries";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/metrics/application", appAuth::authenticate, access::requireProject, metricsController::application);
        api.get("/metrics/stats", appAuth::authenticate, access::requireProject, metricsController::stats);
        api.get("/metrics/server", appAuth::authenticate, access::requireProject, metricsController::server);
        api.post("/metrics/query", appAuth::authenticate, access::requireProject, metricQueryController::query);
        api.post("/metrics/exemplars", appAuth::authenticate, access::requireProject, metricQueryController::exemplars);
        api.get("/metrics/discover", appAuth::authenticate, access::requireProject, metricDiscoveryController::metrics);
        api.get("/metrics/discover/instances", appAuth::authenticate, access::requireProject, metricDiscoveryController::instances);
        api.get("/metrics/discover/tags", appAuth::authenticate, access::requireProject, metricDiscoveryController::tagValues);
        api.get("/metrics/discover/org", appAuth::authenticate, metricDiscoveryController::organization);
        api.put("/metrics/registry", appAuth::authenticate, access::requireProject, access::requireWrite, metricQueryController::updateRegistry);
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/query", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, PrometheusApi.answering(prometheusApi::query));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/query_range", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, PrometheusApi.answering(prometheusApi::queryRange));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/series", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, PrometheusApi.answering(prometheusApi::series));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/labels", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, PrometheusApi.answering(prometheusApi::labels));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/query_exemplars", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, PrometheusApi.answering(PrometheusApi::queryExemplars));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/format_query", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, PrometheusApi.answering(PrometheusApi::formatQuery));
        api.get("/prometheus/:projectId/api/v1/label/:name/values", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, PrometheusApi.answering(prometheusApi::labelValues));
        api.get("/prometheus/:projectId/api/v1/metadata", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, PrometheusApi.answering(prometheusApi::metadata));
        api.get("/prometheus/:projectId/api/v1/status/buildinfo", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, PrometheusApi.answering(PrometheusApi::buildInfo));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/query", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(lokiApi::query));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/query_range", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(lokiApi::queryRange));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/series", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(lokiApi::series));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/labels", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(lokiApi::labels));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/index/stats", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(lokiApi::indexStats));
        api.get("/loki/:projectId/loki/api/v1/label", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(lokiApi::labels));
        api.get("/loki/:projectId/loki/api/v1/label/:name/values", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(lokiApi::labelValues));
        api.get("/loki/:projectId/loki/api/v1/detected_fields", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(lokiApi::detectedFields));
        api.get("/loki/:projectId/loki/api/v1/detected_labels", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(LokiApi::detectedLabels));
        api.get("/loki/:projectId/loki/api/v1/patterns", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(LokiApi::patterns));
        api.get("/loki/:projectId/loki/api/v1/index/volume", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(LokiApi::volume));
        api.get("/loki/:projectId/loki/api/v1/index/volume_range", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(LokiApi::volumeRange));
        api.get("/loki/:projectId/loki/api/v1/status/buildinfo", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, appAuth::authenticate, access::requireProject, LokiApi.answering(LokiApi::buildInfo));
        api.get("/saved-filters", appAuth::authenticate, access::requireProject, transactional::handle, savedFilterController::list);
        api.post("/saved-filters", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, savedFilterController::create);
        api.put("/saved-filters/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, savedFilterController::update);
        api.delete("/saved-filters/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, savedFilterController::delete);
    }
}
