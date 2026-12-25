package com.tracewayapp.traceway.web.limits;

import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.services.ingest.EnvNumber;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.RequestBody;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reads bodies before their request takes a place in a queue, within a budget of memory for all of them. A body that does
 * not fit the budget is read by its controller instead.
 */
final class BodyPrefetch {
    private static final int DEFAULT_BUDGET_MB = 64;
    private static final int REQUEST_SHARE = 4;

    private final long budget = (long) EnvNumber.notNegative("INGEST_PREFETCH_BUDGET_MB", DEFAULT_BUDGET_MB) << 20;
    private final AtomicLong used = new AtomicLong();

    /** The bytes taken from the budget, to {@link #release} when the request is done; zero when the body was not read. */
    long read(ApiRequest request, Duration idle, Duration total, long maxBytes) {
        RequestBody body = request.body();
        long length = body.declaredLength();
        String skipped = length <= 0 ? "no_length" : length > maxBytes || length > budget / REQUEST_SHARE ? "too_large"
                : !take(length) ? "budget_full" : null;
        if (skipped != null) {
            Monitoring.setAttribute("ingest.body.prefetch_skipped", skipped);
            Monitoring.count("traceway.ingest.prefetch.skipped", 1, Map.of("reason", skipped));
            return 0;
        }
        Monitoring.metricMax("traceway.ingest.prefetch.budget_used_pcnt", 100.0 * used.get() / budget, Map.of());
        body.guard(idle, total);
        Monitoring.setAttribute("ingest.body.prefetched", "true");
        try (TracedSpan _ = Monitoring.startSpan("ingest.read_body")) {
            body.buffer();
        } catch (IOException e) {
            release(length);
            throw UploadRefusals.of(request, e, "Could not read request body");
        } finally {
            UploadBody.recordWire(body);
        }
        return length;
    }

    void release(long bytes) {
        used.addAndGet(-bytes);
    }

    private boolean take(long bytes) {
        if (used.addAndGet(bytes) <= budget) {
            return true;
        }
        release(bytes);
        return false;
    }
}
