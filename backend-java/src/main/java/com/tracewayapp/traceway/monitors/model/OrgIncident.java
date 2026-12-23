package com.tracewayapp.traceway.monitors.model;

import com.tracewayapp.traceway.json.Nullable;

import java.time.Instant;
import java.util.UUID;

/** An incident with the names of what it belongs to. */
public record OrgIncident(int id, Integer checkId, UUID projectId, Integer statusPageId, String title, Instant startedAt,
                          Instant resolvedAt, String errorMessage, @Nullable String checkName, @Nullable String statusPageName) {}
