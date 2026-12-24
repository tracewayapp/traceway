package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.accounts.AccountsBindings;
import com.tracewayapp.traceway.agentauth.AgentAuthBindings;
import com.tracewayapp.traceway.alerting.AlertingBindings;
import com.tracewayapp.traceway.alerting.EmbeddedAlertingBindings;
import com.tracewayapp.traceway.dashboards.DashboardsBindings;
import com.tracewayapp.traceway.dashboards.EmbeddedDashboardsBindings;
import com.tracewayapp.traceway.ingest.IngestBindings;
import com.tracewayapp.traceway.monitors.EmbeddedMonitorsBindings;
import com.tracewayapp.traceway.monitors.MonitorsBindings;
import com.tracewayapp.traceway.oncall.OncallBindings;
import com.tracewayapp.traceway.ops.EmbeddedOpsBindings;
import com.tracewayapp.traceway.ops.OpsBindings;
import com.tracewayapp.traceway.projects.ProjectsBindings;
import com.tracewayapp.traceway.queries.EmbeddedQueriesBindings;
import com.tracewayapp.traceway.sdkconfig.SdkConfigBindings;
import com.tracewayapp.traceway.slo.EmbeddedSloBindings;
import com.tracewayapp.traceway.slo.SloBindings;
import com.tracewayapp.traceway.symbolication.SymbolicationBindings;
import com.tracewayapp.traceway.telemetry.EmbeddedTelemetryBindings;
import com.tracewayapp.traceway.telemetry.store.EmbeddedStoreBindings;
import dagger.Component;
import jakarta.inject.Singleton;

/** The server with its telemetry in SQLite or DuckDB. */
@Singleton
@Component(modules = {CoreBindings.class, AccountsBindings.class, AgentAuthBindings.class, AlertingBindings.class,
        DashboardsBindings.class, EmbeddedAlertingBindings.class, EmbeddedDashboardsBindings.class,
        EmbeddedMonitorsBindings.class, EmbeddedOpsBindings.class, EmbeddedQueriesBindings.class, EmbeddedSloBindings.class,
        EmbeddedStoreBindings.class, EmbeddedTelemetryBindings.class, IngestBindings.class, MonitorsBindings.class,
        OncallBindings.class, OpsBindings.class, ProjectsBindings.class, SdkConfigBindings.class, SloBindings.class,
        SymbolicationBindings.class})
interface EmbeddedServer extends ServerComponent {
    @Component.Factory
    interface Factory extends ServerComponent.Factory {}
}
