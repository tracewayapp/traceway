package com.tracewayapp.traceway.monitoring.report;

import com.tracewayapp.traceway.monitoring.report.ReplicaBaselines.Counters;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Go's ch_event_baselines_test. */
class ReplicaBaselinesTest {
    private static final Instant START = Instant.ofEpochSecond(1_000_000);

    private final ReplicaBaselines baselines = new ReplicaBaselines();

    private static Counters counters(double rows, double failed) {
        return new Counters(rows, failed, 0, 0);
    }

    @Test
    void replicasAreNeverSubtractedFromEachOther() {
        assertEquals(Optional.empty(), baselines.advance("a", counters(786_000_000, 0), START));
        assertEquals(Optional.empty(), baselines.advance("c", counters(29_000_000, 0), START.plusSeconds(60)));
        double failed = 0;
        for (int round = 1; round <= 5; round++) {
            Instant at = START.plusSeconds(120L * round);
            Counters a = baselines.advance("a", counters(786_000_000 + 240_000 * round, 0), at).orElseThrow();
            Counters c = baselines.advance("c", counters(29_000_000 + 240_000 * round, 1), at.plusSeconds(60)).orElseThrow();
            assertEquals(240_000, a.insertedRows());
            assertEquals(240_000, c.insertedRows());
            failed += a.failedInserts() + c.failedInserts();
        }
        assertEquals(1, failed);
    }

    @Test
    void aRestartedServerCountsFromZero() {
        baselines.advance("a", counters(500, 3), START);
        assertEquals(Optional.of(counters(20, 1)), baselines.advance("a", counters(20, 1), START.plusSeconds(60)));
    }

    @Test
    void aServerNotSeenForAnHourIsForgotten() {
        baselines.advance("a", counters(20, 0), START);
        Instant later = START.plus(Duration.ofMinutes(61));
        assertEquals(Optional.empty(), baselines.advance("b", counters(7, 0), later));
        assertEquals(Optional.empty(), baselines.advance("a", counters(40, 0), later));
    }
}
