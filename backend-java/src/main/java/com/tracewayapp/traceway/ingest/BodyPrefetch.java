package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.RequestBody;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Reads a body of declared length into memory ahead of the admission gate, so a client on a slow link holds none of the
 * slots that bound decoding and storing. What is read ahead is capped by a budget of the whole process; a body over its share,
 * without a length, or arriving while the budget is spent is read under the slot instead.
 */
final class BodyPrefetch implements Handler {
    private static final int DEFAULT_BUDGET_MB = 64;
    /** One request may take at most this fraction, so a large upload cannot shut every other request out. */
    private static final int REQUEST_SHARE = 4;

    private static final class Budget {
        static final Budget SHARED = new Budget((long) EnvNumber.notNegative("INGEST_PREFETCH_BUDGET_MB", DEFAULT_BUDGET_MB) << 20);

        final long limit;
        final AtomicLong used = new AtomicLong();

        Budget(long limit) {
            this.limit = limit;
        }

        boolean tryTake(long bytes) {
            while (true) {
                long current = used.get();
                if (current + bytes > limit) {
                    return false;
                }
                if (used.compareAndSet(current, current + bytes)) {
                    return true;
                }
            }
        }
    }

    private final Duration idle;
    private final Duration total;
    private final LongSupplier maxBytes;

    /** @param maxBytes the route's cap on the raw body; a longer one is left to the handler, which rejects it */
    BodyPrefetch(Duration idle, Duration total, LongSupplier maxBytes) {
        this.idle = idle;
        this.total = total;
        this.maxBytes = maxBytes;
    }

    @Override
    public void handle(Ctx c) throws Exception {
        Budget budget = Budget.SHARED;
        RequestBody body = c.requestBody();
        long length = body.declaredLength();
        String skip = length <= 0 ? "no_length"
                : length > maxBytes.getAsLong() || length > budget.limit / REQUEST_SHARE ? "too_large"
                : !budget.tryTake(length) ? "budget_full" : null;
        if (skip != null) {
            Monitoring.setAttribute("ingest.body.prefetch_skipped", skip);
            Monitoring.count("traceway.ingest.prefetch.skipped", 1, Map.of("reason", skip));
            c.next();
            return;
        }
        try {
            Monitoring.metricMax("traceway.ingest.prefetch.budget_used_pcnt", 100.0 * budget.used.get() / budget.limit, Map.of());
            body.guard(idle, total);
            Monitoring.setAttribute("ingest.body.prefetched", "true");
            try (TracedSpan _ = Monitoring.startSpan("ingest.read_body")) {
                body.buffer();
            } catch (IOException e) {
                IngestBody.recordWire(body);
                Bodies.rejectIngestBindError(c, e, "Could not read request body");
                c.abort();
                return;
            }
            IngestBody.recordWire(body);
            c.next();
        } finally {
            budget.used.addAndGet(-length);
        }
    }
}
