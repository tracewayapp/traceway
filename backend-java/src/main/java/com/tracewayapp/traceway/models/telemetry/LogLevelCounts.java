package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;

/** How many logs of each level fall into one bucket of time. */
public record LogLevelCounts(Instant start, long fatal, long error, long warn, long info, long debug, long trace, long unknown) {
    public long total() {
        return fatal + error + warn + info + debug + trace + unknown;
    }
}
