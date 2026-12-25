package com.tracewayapp.traceway.models.dashboards;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;

public record DashboardTemplate(int id, String key, String name, String description, String category, RawJson definition,
                                Instant createdAt, Instant updatedAt) {}
