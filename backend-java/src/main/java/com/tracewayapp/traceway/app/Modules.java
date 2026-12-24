package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.accounts.AccountsModule;
import com.tracewayapp.traceway.agentauth.AgentAuthModule;
import com.tracewayapp.traceway.alerting.AlertingModule;
import com.tracewayapp.traceway.dashboards.DashboardsModule;
import com.tracewayapp.traceway.ingest.IngestModule;
import com.tracewayapp.traceway.mcp.McpModule;
import com.tracewayapp.traceway.monitors.MonitorsModule;
import com.tracewayapp.traceway.oncall.OncallModule;
import com.tracewayapp.traceway.ops.OpsModule;
import com.tracewayapp.traceway.projects.ProjectsModule;
import com.tracewayapp.traceway.queries.QueriesModule;
import com.tracewayapp.traceway.sdkconfig.SdkConfigModule;
import com.tracewayapp.traceway.symbolication.SymbolicationModule;
import com.tracewayapp.traceway.telemetry.TelemetryModule;
import jakarta.inject.Inject;
import java.util.List;

/** Every module of the server, in startup order. Extensions come after them. */
final class Modules {
    private final List<Module> all;

    @Inject
    Modules(CoreModule core, AccountsModule accounts, ProjectsModule projects, AgentAuthModule agentAuth,
            SymbolicationModule symbolication, IngestModule ingest, TelemetryModule telemetry, QueriesModule queries,
            DashboardsModule dashboards, AlertingModule alerting, OncallModule oncall, MonitorsModule monitors,
            SdkConfigModule sdkConfig, McpModule mcp, OpsModule ops) {
        all = List.of(core, accounts, projects, agentAuth, symbolication, ingest, telemetry, queries, dashboards, alerting,
                oncall, monitors, sdkConfig, mcp, ops);
    }

    List<Module> all() {
        return all;
    }
}
