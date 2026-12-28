package com.tracewayapp.traceway.web.limits;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.web.ApiRequest;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpHeaders;

/** The places of one {@link Admission.Queue} and the queue in front of them. */
final class AdmissionGate {
    private static final int WAITERS_PER_SLOT = 16;
    private static final int MIN_WAITERS = 64;

    private final Map<String, String> tags;
    private final int capacity;
    private final Slots slots;
    private final Duration wait;
    private final ApiException rejection;
    private final Runnable rejected;

    /**
     * @param name     the {@code gate} tag of its metrics
     * @param message  what a rejected request is told
     * @param rejected runs when one is
     */
    AdmissionGate(String name, int capacity, Duration wait, String message, int retryAfterSeconds, Runnable rejected) {
        this.tags = Map.of("gate", name);
        this.capacity = capacity;
        // One that waits holds a connection and no body, so their number follows what the slots serve, not memory.
        this.slots = new Slots(capacity, (int) Math.clamp((long) WAITERS_PER_SLOT * capacity, MIN_WAITERS, Integer.MAX_VALUE));
        this.wait = wait;
        this.rejection = new ApiException(503, message).with(HttpHeaders.RETRY_AFTER, Integer.toString(retryAfterSeconds));
        this.rejected = rejected;
    }

    /** Takes places, which {@link #leave} gives back. False when the client left before it got them. */
    boolean enter(ApiRequest request, int places) {
        return switch (acquire(request, places)) {
            case TAKEN -> {
                // Time spent parked here is not held against the client's upload rate.
                request.body().restart();
                yield true;
            }
            case GIVEN_UP -> false;
            case BUSY -> {
                rejected.run();
                throw rejection;
            }
        };
    }

    void leave(int places) {
        slots.release(places);
    }

    /**
     * Reports, per export interval, the largest share of the slots in use and the longest wait for one. Both rise before the
     * first rejection, which is all the reject counter can show.
     */
    private Slots.Outcome acquire(ApiRequest request, int places) {
        try (TracedSpan span = Monitoring.startSpan("admission.wait")) {
            span.set("admission.capacity", capacity);
            long start = System.nanoTime();
            // Only a body that was read tells an end of the connection from more of the body.
            Slots.Outcome outcome = slots.take(places, wait, () -> request.body().ended() && request.clientGone());
            if (outcome == Slots.Outcome.TAKEN) {
                Monitoring.metricMax("traceway.admission.in_use_pcnt", 100.0 * slots.used() / capacity, tags);
                Monitoring.metricMax("traceway.admission.wait_ms", (System.nanoTime() - start) / 1000 / 1000.0, tags);
            }
            return outcome;
        }
    }
}
