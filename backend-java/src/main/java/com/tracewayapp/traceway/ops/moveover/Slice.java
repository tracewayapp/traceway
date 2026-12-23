package com.tracewayapp.traceway.ops.moveover;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** The times {@code from <= t < to}. */
record Slice(Instant from, Instant to) {
    Duration width() {
        return Duration.between(from, to);
    }

    Slice widened(Duration by) {
        return new Slice(from.minus(by), to.plus(by));
    }

    Slice including(Instant time) {
        return new Slice(time.isBefore(from) ? time : from, time.isAfter(to) ? time : to);
    }

    /** Whole seconds around the slice, for looking up what a store kept with less precision. */
    Slice wholeSeconds() {
        return new Slice(from.truncatedTo(ChronoUnit.SECONDS), to.plusSeconds(1));
    }
}
