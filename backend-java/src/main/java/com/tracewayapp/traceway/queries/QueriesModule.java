package com.tracewayapp.traceway.queries;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.queries.logquery.ClickHouseLogStore;
import com.tracewayapp.traceway.queries.logquery.LogStore;
import com.tracewayapp.traceway.queries.logquery.SqliteLogStore;
import com.tracewayapp.traceway.queries.promquery.ClickHouseMetricStore;
import com.tracewayapp.traceway.queries.promquery.MetricStore;
import com.tracewayapp.traceway.queries.promquery.SqliteMetricStore;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.Stub;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Refusal;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.metrics.MetricDiscoveryController;
import com.tracewayapp.traceway.metrics.MetricQueryController;
import com.tracewayapp.traceway.metrics.MetricsController;
import com.tracewayapp.traceway.metrics.SavedFilterController;
import com.tracewayapp.traceway.middleware.ApiErrors;
import com.tracewayapp.traceway.middleware.Transactional;
import java.util.List;

/**
 * The queries domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
 */
public final class QueriesModule implements Module {
    @Override
    public String name() {
        return "queries";
    }

    @Override
    public void init(App app) {
        if (Db.storage() == Storage.SQLITE) {
            Repositories.register(MetricStore.class, new SqliteMetricStore(Db.telemetry()));
            Repositories.register(LogStore.class, new SqliteLogStore(Db.telemetry()));
        } else if (Db.storage() == Storage.PGCH) {
            Repositories.register(MetricStore.class, new ClickHouseMetricStore());
            Repositories.register(LogStore.class, new ClickHouseLogStore());
        }
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/metrics/application", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Refusal.answering(MetricsController::application));
        api.get("/metrics/stats", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Refusal.answering(MetricsController::stats));
        api.get("/metrics/server", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Refusal.answering(MetricsController::server));
        api.post("/metrics/query", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Refusal.answering(MetricQueryController::query));
        api.post("/metrics/exemplars", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Refusal.answering(MetricQueryController::exemplars));
        api.get("/metrics/discover", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Refusal.answering(MetricDiscoveryController::metrics));
        api.get("/metrics/discover/instances", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Refusal.answering(MetricDiscoveryController::instances));
        api.get("/metrics/discover/tags", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Refusal.answering(MetricDiscoveryController::tagValues));
        api.get("/metrics/discover/org", AppAuth.USE_APP_AUTH, Refusal.answering(MetricDiscoveryController::organization));
        api.put("/metrics/registry", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Refusal.answering(MetricQueryController::updateRegistry));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/query", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("PrometheusAPIController.Query"));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/query_range", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("PrometheusAPIController.QueryRange"));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/series", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("PrometheusAPIController.Series"));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/labels", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("PrometheusAPIController.Labels"));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/query_exemplars", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("PrometheusAPIController.QueryExemplars"));
        api.match(List.of("GET", "POST"), "/prometheus/:projectId/api/v1/format_query", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("PrometheusAPIController.FormatQuery"));
        api.get("/prometheus/:projectId/api/v1/label/:name/values", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("PrometheusAPIController.LabelValues"));
        api.get("/prometheus/:projectId/api/v1/metadata", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("PrometheusAPIController.Metadata"));
        api.get("/prometheus/:projectId/api/v1/status/buildinfo", ApiErrors.PROMETHEUS_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("PrometheusAPIController.BuildInfo"));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/query", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.Query"));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/query_range", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.QueryRange"));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/series", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.Series"));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/labels", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.Labels"));
        api.match(List.of("GET", "POST"), "/loki/:projectId/loki/api/v1/index/stats", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.IndexStats"));
        api.get("/loki/:projectId/loki/api/v1/label", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.Labels"));
        api.get("/loki/:projectId/loki/api/v1/label/:name/values", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.LabelValues"));
        api.get("/loki/:projectId/loki/api/v1/detected_fields", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.DetectedFields"));
        api.get("/loki/:projectId/loki/api/v1/detected_labels", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.DetectedLabels"));
        api.get("/loki/:projectId/loki/api/v1/patterns", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.Patterns"));
        api.get("/loki/:projectId/loki/api/v1/index/volume", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.Volume"));
        api.get("/loki/:projectId/loki/api/v1/index/volume_range", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.VolumeRange"));
        api.get("/loki/:projectId/loki/api/v1/status/buildinfo", ApiErrors.LOKI_ERRORS, ApiErrors.BASIC_AUTH_TOKEN, AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LokiAPIController.BuildInfo"));
        api.get("/saved-filters", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(SavedFilterController::list));
        api.post("/saved-filters", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(SavedFilterController::create));
        api.put("/saved-filters/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(SavedFilterController::update));
        api.delete("/saved-filters/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(SavedFilterController::delete));
    }
}
