package com.tracewayapp.traceway.app;

import java.util.List;

/**
 * Every module of the server, in startup order. Each domain registers its routes, repositories and workers in its
 * own {@code *Module} class; this list is the only shared registration point.
 */
public final class Modules {
    private Modules() {}

    public static final List<Module> ALL = List.of(
            new com.tracewayapp.traceway.accounts.AccountsModule(),
            new com.tracewayapp.traceway.projects.ProjectsModule(),
            new com.tracewayapp.traceway.agentauth.AgentAuthModule(),
            new com.tracewayapp.traceway.symbolication.SymbolicationModule(),
            new com.tracewayapp.traceway.ingest.IngestModule(),
            new com.tracewayapp.traceway.telemetry.TelemetryModule(),
            new com.tracewayapp.traceway.queries.QueriesModule(),
            new com.tracewayapp.traceway.dashboards.DashboardsModule(),
            new com.tracewayapp.traceway.alerting.AlertingModule(),
            new com.tracewayapp.traceway.oncall.OncallModule(),
            new com.tracewayapp.traceway.monitors.MonitorsModule(),
            new com.tracewayapp.traceway.sdkconfig.SdkConfigModule(),
            new com.tracewayapp.traceway.mcp.McpModule(),
            new com.tracewayapp.traceway.ops.OpsModule());
}
