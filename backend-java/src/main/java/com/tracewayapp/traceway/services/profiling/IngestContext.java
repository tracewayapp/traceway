package com.tracewayapp.traceway.services.profiling;

import java.time.Instant;

/**
 * What an upload does not say about itself.
 *
 * @param defaultService the service of a profile that names none
 */
record IngestContext(String defaultService, String serverName, String appVersion, Instant receivedAt,
        LabelAllowlist labels) {}
