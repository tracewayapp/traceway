package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;

import static com.tracewayapp.traceway.services.sdkconfig.document.Overlay.firstSet;

/**
 * The aggregates an SDK builds on the device. The per-signal settings govern the detailed events of the same measurements,
 * so a signal can be off while its numbers are still charted.
 *
 * @param sampleRate the share of sessions that record metrics; ingest weights their counts by its inverse
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MetricsSettings(Boolean enabled, Double sampleRate, Integer flushSeconds) {
    static final int MIN_FLUSH_SECONDS = 30;
    static final int MAX_FLUSH_SECONDS = 3600;
    /** Ingest caps a client's weight at 1000, so a lower rate would be undercounted. */
    static final double MIN_SAMPLE_RATE = 0.001;

    static MetricsSettings overlay(MetricsSettings base, MetricsSettings top) {
        if (base == null || top == null) {
            return firstSet(top, base);
        }
        return new MetricsSettings(firstSet(top.enabled, base.enabled), firstSet(top.sampleRate, base.sampleRate),
                firstSet(top.flushSeconds, base.flushSeconds));
    }

    static MetricsSettings switchedOff(MetricsSettings base) {
        return overlay(base, new MetricsSettings(false, null, null));
    }
}
