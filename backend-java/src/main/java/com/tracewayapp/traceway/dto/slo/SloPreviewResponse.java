package com.tracewayapp.traceway.dto.slo;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * What an indicator would have measured lately.
 *
 * @param sli the percentage of good events, null without events
 */
public record SloPreviewResponse(Instant from, long good, @Nullable Double sli, Instant to, long total) {}
