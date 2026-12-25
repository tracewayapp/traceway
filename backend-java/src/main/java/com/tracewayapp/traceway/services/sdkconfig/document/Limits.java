package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.Map;

/**
 * What the organization's plan accepts at ingest. The SDK holds every signal at or below it even while a trigger or capture
 * streams, so it never uploads what would be dropped. Only {@link Settings#limitedTo} writes it.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Limits(@OmitEmpty Map<String, Mode> signals, Mode replay, Mode metrics) {}
