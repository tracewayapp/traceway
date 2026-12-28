package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.models.telemetry.EndpointStats;
import com.tracewayapp.traceway.models.telemetry.Impact;
import java.time.Instant;

/**
 * What the requests of an endpoint add up to.
 *
 * @param offsetMs    how much slower than others the endpoint may be
 * @param percentiles the 50th, 95th and 99th of the durations of requests that did not stream
 */
record EndpointGroup(String endpoint, long total, double avgDuration, Instant lastSeen, long offsetMs, long serverErrors,
                     long clientErrors, long satisfied, long tolerating, long bad, boolean isStream, boolean hasRoot,
                     boolean hasNonRoot, double[] percentiles) {
    EndpointStats stats() {
        if (isStream) {
            return new EndpointStats(endpoint, total, 0, 0, 0, 0, lastSeen,
                    Impact.streamScore(endpoint, total, serverErrors, clientErrors),
                    Impact.streamReason(endpoint, total, serverErrors, clientErrors), true, hasRoot, hasNonRoot);
        }
        double p99 = percentiles[2];
        Impact.Input input = new Impact.Input(endpoint, total, satisfied, tolerating, bad, clientErrors, p99, offsetMs);
        return new EndpointStats(endpoint, total, (long) percentiles[0], (long) percentiles[1],
                (long) p99, (long) avgDuration, lastSeen, Impact.score(input), Impact.reason(input), false, hasRoot, hasNonRoot);
    }
}
