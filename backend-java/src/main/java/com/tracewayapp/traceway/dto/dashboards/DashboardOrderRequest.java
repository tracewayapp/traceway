package com.tracewayapp.traceway.dto.dashboards;

import jakarta.validation.constraints.NotEmpty;
import java.util.List;

/** The dashboards of a project in the order of its tabs, each exactly once. */
public record DashboardOrderRequest(@NotEmpty List<Integer> dashboardIds) {}
