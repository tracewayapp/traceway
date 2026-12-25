package com.tracewayapp.traceway.models.synthetics;

import java.time.Instant;

/**
 * The liveness row of a remote browser runner. Runners are operator infrastructure: they share one secret and register
 * themselves by name, so there are no credentials and no tenant here.
 */
public record SyntheticRunner(int id, String name, String version, Instant firstSeenAt, Instant lastSeenAt) {}
