package com.tracewayapp.traceway.queries;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.metrics.MetricDiscoveryController;
import com.tracewayapp.traceway.metrics.MetricQueryController;
import com.tracewayapp.traceway.metrics.MetricsController;
import com.tracewayapp.traceway.metrics.SavedFilterController;
import com.tracewayapp.traceway.middleware.ApiErrors;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.queries.api.LokiApi;
import com.tracewayapp.traceway.queries.api.PrometheusApi;
import com.tracewayapp.traceway.queries.logquery.ClickHouseLogStore;
import com.tracewayapp.traceway.queries.logquery.EmbeddedLogStore;
import com.tracewayapp.traceway.queries.logquery.LogStore;
import com.tracewayapp.traceway.queries.promquery.ClickHouseMetricStore;
import com.tracewayapp.traceway.queries.promquery.EmbeddedMetricStore;
import com.tracewayapp.traceway.queries.promquery.MetricStore;
import com.tracewayapp.traceway.queries.tracequery.ClickHouseSpanStore;
import com.tracewayapp.traceway.queries.tracequery.EmbeddedSpanStore;
import com.tracewayapp.traceway.queries.tracequery.SpanStore;
import java.util.List;

/**
 * The queries domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
public final class QueriesModule implements Module {
    @Override
    public String name() {
        return "queries";
    }

    @Override
    public void init(App app) {
        if (Db.storage() != Storage.PGCH) {
            Repositories.register(MetricStore.class, EmbeddedMetricStore.of(Db.telemetry()));
            Repositories.register(LogStore.class, EmbeddedLogStore.of(Db.telemetry()));
            Repositories.register(SpanStore.class, new EmbeddedSpanStore(Db.telemetry()));
        } else {
            Repositories.register(MetricStore.class, new ClickHouseMetricStore());
            Repositories.register(LogStore.class, new ClickHouseLogStore());
            Repositories.register(SpanStore.class, new ClickHouseSpanStore());
        }
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/metrics/application", AppAuth::authenticate, Access::requireProject, MetricsController::application);
        api.get("/metrics/stats", AppAuth::authenticate, Access::requireProject, MetricsController::stats);
        api.get("/metrics/server", AppAuth::authenticate, Access::requireProject, MetricsController::server);
        api.post("/metrics/query", AppAuth::authenticate, Access::requireProject, MetricQueryController::query);
        api.post("/metrics/exemplars", AppAuth::authenticate, Access::requireProject, MetricQueryController::exemplars);
        api.get("/metrics/discover", AppAuth::authenticate, Access::requireProject, MetricDiscoveryController::metrics);
        api.get("/metrics/discover/instances", AppAuth::authenticate, Access::requireProject, MetricDiscoveryController::instances);
        api.get("/metrics/discover/tags", AppAuth::authenticate, Access::requireProject, MetricDiscoveryController::tagValues);
        api.get("/metrics/discover/org", AppAuth::authenticate, MetricDiscoveryController::organization);
        api.put("/metrics/registry", AppAuth::authenticate, Access::requireProject, Access::requireWrite, MetricQueryController::updateRegistry);
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/query", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, PrometheusApi.answering(PrometheusApi::query));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/query_range", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, PrometheusApi.answering(PrometheusApi::queryRange));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/series", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, PrometheusApi.answering(PrometheusApi::series));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/labels", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, PrometheusApi.answering(PrometheusApi::labels));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/query_exemplars", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, PrometheusApi.answering(PrometheusApi::queryExemplars));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/format_query", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, PrometheusApi.answering(PrometheusApi::formatQuery));
        api.get("/prometheus/:projectId/api/v1/label/:name/values", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, PrometheusApi.answering(PrometheusApi::labelValues));
        api.get("/prometheus/:projectId/api/v1/metadata", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, PrometheusApi.answering(PrometheusApi::metadata));
        api.get("/prometheus/:projectId/api/v1/status/buildinfo", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, PrometheusApi.answering(PrometheusApi::buildInfo));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/query", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::query));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/query_range", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::queryRange));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/series", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::series));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/labels", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::labels));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/index/stats", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::indexStats));
        api.get("/loki/:projectId/loki/api/v1/label", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::labels));
        api.get("/loki/:projectId/loki/api/v1/label/:name/values", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::labelValues));
        api.get("/loki/:projectId/loki/api/v1/detected_fields", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::detectedFields));
        api.get("/loki/:projectId/loki/api/v1/detected_labels", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::detectedLabels));
        api.get("/loki/:projectId/loki/api/v1/patterns", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::patterns));
        api.get("/loki/:projectId/loki/api/v1/index/volume", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::volume));
        api.get("/loki/:projectId/loki/api/v1/index/volume_range", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::volumeRange));
        api.get("/loki/:projectId/loki/api/v1/status/buildinfo", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth::authenticate, Access::requireProject, LokiApi.answering(LokiApi::buildInfo));
        api.get("/saved-filters", AppAuth::authenticate, Access::requireProject, Transactional::handle, SavedFilterController::list);
        api.post("/saved-filters", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, SavedFilterController::create);
        api.put("/saved-filters/:id", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, SavedFilterController::update);
        api.delete("/saved-filters/:id", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, SavedFilterController::delete);
    }
}
