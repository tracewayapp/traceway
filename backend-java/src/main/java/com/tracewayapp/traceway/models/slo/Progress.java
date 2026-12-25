package com.tracewayapp.traceway.models.slo;

import java.time.Instant;

/**
 * How far an objective has been computed.
 *
 * @param lastClosed the end of the last whole slice
 * @param gapFrom null, like {@code gapTo}, without a gap
 */
public record Progress(Instant lastClosed, Instant historyFrom, Instant gapFrom, Instant gapTo) {}
