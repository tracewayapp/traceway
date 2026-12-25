package com.tracewayapp.traceway.dto.telemetry;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** When about the record of a detail page was made, under either name. Only makes finding it cheap, so it may be left out. */
public record RecordedAtHint(@Nullable Instant recordedAt, @Nullable Instant startedAt) {
    public @Nullable Instant at() {
        return recordedAt == null ? startedAt : recordedAt;
    }
}
