package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.accounts.AccountsBindings;
import com.tracewayapp.traceway.agentauth.AgentAuthBindings;
import com.tracewayapp.traceway.alerting.AlertingBindings;
import com.tracewayapp.traceway.alerting.ClickHouseAlertingBindings;
import com.tracewayapp.traceway.dashboards.ClickHouseDashboardsBindings;
import com.tracewayapp.traceway.dashboards.DashboardsBindings;
import com.tracewayapp.traceway.ingest.ClickHouseIngestBindings;
import com.tracewayapp.traceway.ingest.IngestBindings;
import com.tracewayapp.traceway.monitors.ClickHouseMonitorsBindings;
import com.tracewayapp.traceway.monitors.MonitorsBindings;
import com.tracewayapp.traceway.oncall.OncallBindings;
import com.tracewayapp.traceway.ops.ClickHouseOpsBindings;
import com.tracewayapp.traceway.ops.OpsBindings;
import com.tracewayapp.traceway.projects.ProjectsBindings;
import com.tracewayapp.traceway.queries.ClickHouseQueriesBindings;
import com.tracewayapp.traceway.sdkconfig.SdkConfigBindings;
import com.tracewayapp.traceway.slo.ClickHouseSloBindings;
import com.tracewayapp.traceway.slo.SloBindings;
import com.tracewayapp.traceway.symbolication.SymbolicationBindings;
import com.tracewayapp.traceway.telemetry.ClickHouseTelemetryBindings;
import dagger.Component;
import jakarta.inject.Singleton;

/** The server with its telemetry in ClickHouse. */
@Singleton
@Component(modules = {CoreBindings.class, AccountsBindings.class, AgentAuthBindings.class, AlertingBindings.class,
        ClickHouseAlertingBindings.class, ClickHouseDashboardsBindings.class, ClickHouseIngestBindings.class,
        ClickHouseMonitorsBindings.class, ClickHouseOpsBindings.class, ClickHouseQueriesBindings.class,
        ClickHouseSloBindings.class, ClickHouseTelemetryBindings.class, DashboardsBindings.class, IngestBindings.class,
        MonitorsBindings.class, OncallBindings.class, OpsBindings.class, ProjectsBindings.class, SdkConfigBindings.class,
        SloBindings.class, SymbolicationBindings.class})
interface ClickHouseServer extends ServerComponent {
    @Component.Factory
    interface Factory extends ServerComponent.Factory {}
}
