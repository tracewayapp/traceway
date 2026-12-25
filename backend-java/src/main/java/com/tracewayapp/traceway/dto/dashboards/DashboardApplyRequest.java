package com.tracewayapp.traceway.dto.dashboards;

import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;

/** Every project that shows a dashboard from now on. */
public record DashboardApplyRequest(@NotNull List<UUID> projectIds) {}
