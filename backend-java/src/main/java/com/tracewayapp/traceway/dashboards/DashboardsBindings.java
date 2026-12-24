package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.metrics.SavedFilterRepository;
import com.tracewayapp.traceway.metrics.SqlSavedFilterRepository;
import dagger.Binds;

/** The repositories of dashboards in the main database. */
@dagger.Module
public abstract class DashboardsBindings {
    private DashboardsBindings() {}

    @Binds
    abstract DashboardRepository dashboardRepository(SqlDashboardRepository implementation);

    @Binds
    abstract DashboardTemplateRepository dashboardTemplateRepository(SqlDashboardTemplateRepository implementation);

    @Binds
    abstract SavedFilterRepository savedFilterRepository(SqlSavedFilterRepository implementation);
}
