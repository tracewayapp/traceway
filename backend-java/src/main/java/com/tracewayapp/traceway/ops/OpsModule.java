package com.tracewayapp.traceway.ops;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.ServiceAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.ops.health.HealthDeepController;
import com.tracewayapp.traceway.ops.report.IngestTelemetry;
import com.tracewayapp.traceway.ops.report.Reporters;

/** Runs the server: its health for operators, its metrics about itself, and the upkeep of its databases and files. */
public final class OpsModule implements Module {
    private Reporters reporters;

    @Override
    public String name() {
        return "ops";
    }

    @Override
    public void init(App app) {
        IngestMetrics.install(new IngestTelemetry());
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/health/deep", ServiceAuth.useHealthDeepToken(app.config()), HealthDeepController::get);
    }

    @Override
    public void start(App app) {
        if (Monitoring.enabled()) {
            reporters = Reporters.start();
        }
    }

    @Override
    public void stop(App app) {
        if (reporters != null) {
            reporters.close();
        }
    }
}
