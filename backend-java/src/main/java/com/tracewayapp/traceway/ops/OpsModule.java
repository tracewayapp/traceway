package com.tracewayapp.traceway.ops;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.ServiceAuth;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.ingest.client.ClientMetrics;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.ops.health.HealthDeepController;
import com.tracewayapp.traceway.ops.moveover.ClickHouseLegacyRepository;
import com.tracewayapp.traceway.ops.moveover.EmbeddedLegacyRepository;
import com.tracewayapp.traceway.ops.moveover.LegacyRepository;
import com.tracewayapp.traceway.ops.report.IngestTelemetry;
import com.tracewayapp.traceway.ops.report.Reporters;
import com.tracewayapp.traceway.ops.retention.Retention;
import com.tracewayapp.traceway.slo.Slos;

/** Runs the server: its health for operators, its metrics about itself, and the upkeep of its databases and files. */
public final class OpsModule implements Module {
    private Reporters reporters;
    private Retention retention;

    @Override
    public String name() {
        return "ops";
    }

    @Override
    public void init(App app) {
        ClientMetrics.countInstancesWith(Slos::instances);
        IngestMetrics.install(new IngestTelemetry());
        if (Db.storage() != Storage.PGCH) {
            Repositories.register(LegacyRepository.class, new EmbeddedLegacyRepository());
        } else {
            Repositories.register(LegacyRepository.class, new ClickHouseLegacyRepository());
        }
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
        retention = Retention.start(app.config());
    }

    @Override
    public void stop(App app) {
        if (reporters != null) {
            reporters.close();
        }
        if (retention != null) {
            retention.close();
        }
    }
}
