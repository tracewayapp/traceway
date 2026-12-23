package com.tracewayapp.traceway.profiling;

import java.time.Instant;

/**
 * What an upload does not say about itself.
 *
 * @param defaultService the service of a profile that names none
 */
public record IngestContext(String defaultService, String serverName, String appVersion, Instant receivedAt, LabelAllowlist labels) {}
