package com.tracewayapp.traceway.models.clientmetrics;

import java.util.UUID;

/**
 * One thing the guard admitted for a project: a dimension value of a day, or a registration that outlives the day (day 0).
 * Entries are what instances share, so the caps hold for a deployment and survive a restart.
 */
public record GuardEntry(UUID projectId, long day, String scope, String value) {}
