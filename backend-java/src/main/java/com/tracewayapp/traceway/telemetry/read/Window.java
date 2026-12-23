package com.tracewayapp.traceway.telemetry.read;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** The rows of one project in a time range; both ends are included. */
public record Window(UUID projectId, Instant from, Instant to) {
    /** How far from a known time the rows of one trace are looked for ({@code shared/trace_window.go}). */
    static final Duration TRACE = Duration.ofHours(24);
    /** The same for a trace that crosses services. */
    static final Duration DISTRIBUTED_TRACE = Duration.ofHours(48);

    public double minutes() {
        long nanos = Duration.between(from, to).toNanos();
        return Math.max(1, nanos / 60_000_000_000L + nanos % 60_000_000_000L / 60e9);
    }

    /** The project and time conditions every windowed read starts with. */
    Sql where() {
        return Sql.of("project_id = ? AND recorded_at >= ? AND recorded_at <= ?", projectId, from, to);
    }

    /** {@code AND recorded_at ...} within a distance of a time. */
    static Sql around(Instant at, Duration distance) {
        return Sql.of(" AND recorded_at >= ? AND recorded_at <= ?", at.minus(distance), at.plus(distance));
    }
}
