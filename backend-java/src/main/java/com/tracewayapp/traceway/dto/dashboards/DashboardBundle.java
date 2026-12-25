package com.tracewayapp.traceway.dto.dashboards;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** The dashboards of an organization as one file. */
public record DashboardBundle(int schemaVersion, @Nullable List<DashboardDocument> dashboards) {}
