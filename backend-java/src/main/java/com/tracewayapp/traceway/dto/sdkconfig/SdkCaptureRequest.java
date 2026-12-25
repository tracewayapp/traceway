package com.tracewayapp.traceway.dto.sdkconfig;

import org.jspecify.annotations.Nullable;

/** A capture to start: the clients to record, for how long, and how much of what they buffered to upload first. */
public record SdkCaptureRequest(@Nullable Target target, int durationMinutes, @Nullable Double lookbackSeconds,
        @Nullable Boolean replay, String label) {
    /**
     * Whom to record.
     *
     * @param kind {@code instance}, {@code user}, {@code session} or {@code attribute}, the only one with a {@code key}
     */
    public record Target(String kind, String key, String value) {}
}
