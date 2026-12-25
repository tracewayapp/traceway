package com.tracewayapp.traceway.services.clientmetrics;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchFilterTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private final BatchFilter filter = new BatchFilter(1, START);
    private final UUID project = UUID.randomUUID();

    @Test
    void keepsIdsForADay() {
        for (int i = 0; i < 5000; i++) {
            filter.seen(project, "id-" + i, START);
        }
        Instant later = START.plus(Duration.ofHours(25));
        int falsePositives = 0;
        for (int i = 0; i < 5000; i++) {
            assertTrue(filter.seen(project, "id-" + i, later), "forgotten after one rotation");
            falsePositives += filter.seen(project, "new-" + i, later) ? 1 : 0;
        }
        assertTrue(falsePositives <= 2, falsePositives + " false positives");
    }

    @Test
    void separatesProjects() {
        assertFalse(filter.seen(project, "only-once", START));
        assertTrue(filter.seen(project, "only-once", START));
        assertFalse(filter.seen(UUID.randomUUID(), "only-once", START));
    }
}
