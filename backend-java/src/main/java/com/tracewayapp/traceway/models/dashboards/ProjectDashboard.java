package com.tracewayapp.traceway.models.dashboards;

import java.time.Instant;
import java.util.UUID;

public record ProjectDashboard(int id, UUID projectId, int dashboardId, int position, Instant createdAt) {}
