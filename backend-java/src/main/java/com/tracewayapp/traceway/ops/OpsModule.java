package com.tracewayapp.traceway.ops;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.ServiceAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.ingest.client.ClientMetrics;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.ops.health.HealthDeepController;
import com.tracewayapp.traceway.ops.report.Reporters;
import com.tracewayapp.traceway.ops.retention.Retention;
import com.tracewayapp.traceway.slo.SloWorker;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/** Runs the server: its health for operators, its metrics about itself, and the upkeep of its databases and files. */
@Singleton
public final class OpsModule implements Module {
    private final ClientMetrics clientMetrics;
    private final SloWorker sloWorker;
    private final Reporters reporters;
    private final Retention retention;
    private final HealthDeepController healthDeepController;

    @Inject
    OpsModule(ClientMetrics clientMetrics, SloWorker sloWorker, Reporters reporters, Retention retention,
            HealthDeepController healthDeepController) {
        this.clientMetrics = clientMetrics;
        this.sloWorker = sloWorker;
        this.reporters = reporters;
        this.retention = retention;
        this.healthDeepController = healthDeepController;
    }

    @Override
    public String name() {
        return "ops";
    }

    @Override
    public void init(App app) {
        clientMetrics.countInstancesWith(sloWorker::instances);
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/health/deep", ServiceAuth.useHealthDeepToken(app.config()), healthDeepController::get);
    }

    @Override
    public void start(App app) {
        if (Monitoring.enabled()) {
            reporters.start();
        }
        retention.start();
    }

    @Override
    public void stop(App app) {
        reporters.close();
        retention.close();
    }
}
