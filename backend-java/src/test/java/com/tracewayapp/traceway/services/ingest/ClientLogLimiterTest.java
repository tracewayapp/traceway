package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.services.ingest.ClientLogLimiter.Admission;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClientLogLimiterTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant NEXT_WINDOW = NOW.plus(ClientLogLimiter.WINDOW);

    private final ClientLogLimiter limiter = new ClientLogLimiter(10);
    private final UUID project = UUID.randomUUID();

    @Test
    void budgetsAreKeptPerProjectAndAddressAndFlaggedOnceAWindow() {
        assertEquals(new Admission(8, 0, false, false), limiter.admit(project, "192.0.2.1", 8, 0, NOW));
        assertEquals(new Admission(2, 0, true, false), limiter.admit(project, "192.0.2.1", 8, 0, NOW));
        assertEquals(new Admission(0, 0, false, false), limiter.admit(project, "192.0.2.1", 8, 0, NOW));
        assertEquals(new Admission(10, 0, false, false), limiter.admit(project, "192.0.2.2", 10, 0, NOW));
        assertEquals(new Admission(10, 0, false, false), limiter.admit(UUID.randomUUID(), "192.0.2.1", 10, 0, NOW));
        assertEquals(new Admission(10, 0, true, false), limiter.admit(project, "192.0.2.1", 11, 0, NEXT_WINDOW));
    }

    @Test
    void ordinaryRecordsDoNotUseUpThePriorityAllowance() {
        assertEquals(new Admission(10, 0, true, false), limiter.admit(project, "192.0.2.1", 12, 0, NOW));
        assertEquals(new Admission(0, 1, false, false), limiter.admit(project, "192.0.2.1", 0, 1, NOW));
        assertEquals(new Admission(0, 2, false, false), limiter.admit(project, "192.0.2.1", 3, 2, NOW));
    }

    @Test
    void priorityRecordsHaveALimitOfTheirOwn() {
        assertEquals(new Admission(4, 10, true, false), limiter.admit(project, "192.0.2.1", 4, 13, NOW));
        assertEquals(new Admission(0, 0, false, false), limiter.admit(project, "192.0.2.1", 0, 1, NOW));
        assertEquals(new Admission(6, 0, false, false), limiter.admit(project, "192.0.2.1", 6, 0, NOW));
        assertEquals(new Admission(0, 0, false, false), limiter.admit(project, "192.0.2.1", 1, 1, NOW));
        assertEquals(new Admission(10, 10, true, false), limiter.admit(project, "192.0.2.1", 11, 11, NEXT_WINDOW));
    }

    @Test
    void spellingsOfOneAddressShareABudget() {
        limiter.admit(project, "::ffff:192.0.2.1", 10, 0, NOW);
        assertEquals(0, limiter.admit(project, "192.0.2.1", 1, 0, NOW).ordinary());
        limiter.admit(project, "2001:db8::1", 10, 0, NOW);
        assertEquals(0, limiter.admit(project, "2001:0db8:0:0:0:0:0:1", 1, 0, NOW).ordinary());
    }

    @Test
    void refusesNewClientsWhenFullUntilTheWindowEnds() {
        for (int i = 0; i < ClientLogLimiter.MAX_KEYS; i++) {
            limiter.admit(new UUID(1, i), "192.0.2.1", 1, 0, NOW);
        }
        assertEquals(new Admission(0, 0, false, true), limiter.admit(project, "192.0.2.1", 1, 1, NOW));
        assertEquals(new Admission(1, 0, false, false), limiter.admit(project, "192.0.2.1", 1, 0, NEXT_WINDOW));
    }

    @Test
    void concurrentRequestsShareTheBudget() {
        AtomicInteger admitted = new AtomicInteger();
        AtomicInteger flags = new AtomicInteger();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 100; i++) {
                threads.submit(() -> {
                    Admission admission = limiter.admit(project, "192.0.2.1", 3, 0, NOW);
                    admitted.addAndGet(admission.ordinary());
                    flags.addAndGet(admission.flagged() ? 1 : 0);
                });
            }
        }
        assertEquals(10, admitted.get());
        assertEquals(1, flags.get());
    }
}
