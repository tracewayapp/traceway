package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * The time range a request asks about, sent as {@code fromDate} and {@code toDate}. The requests hold it
 * {@code @JsonUnwrapped}: in JSON its fields are among theirs.
 */
public record Period(@JsonProperty("fromDate") Instant from, @JsonProperty("toDate") Instant to) {
    /** A time that was left out. Nothing was recorded then, so a range without an end finds nothing. */
    public static final Instant UNSET = Instant.parse("0001-01-01T00:00:00Z");

    public Period {
        from = from == null ? UNSET : from;
        to = to == null ? UNSET : to;
    }

    public Window window(UUID projectId) {
        return new Window(projectId, from, to);
    }

    /** The length as the spans of a request carry it. */
    public long seconds() {
        Duration length = Duration.between(from, to);
        return (long) Math.rint(length.getSeconds() + length.getNano() / 1e9);
    }

    /** Whether the range ends before it starts. */
    public boolean isReversed() {
        return to.isBefore(from);
    }
}
