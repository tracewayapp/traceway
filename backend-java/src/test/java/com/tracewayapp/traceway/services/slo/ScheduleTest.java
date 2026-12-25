package com.tracewayapp.traceway.services.slo;

import java.time.Duration;
import java.time.Instant;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScheduleTest {
    private static final Duration QUARTER = Duration.ofMinutes(15);
    private static final Duration DAY = Duration.ofHours(24);

    @Test
    void everyPassRunsOncePerIntervalSpreadOverTheTicks() {
        Instant start = Instant.parse("2026-10-27T12:00:00Z");
        int slos = 900;
        int[] runs = new int[slos + 1];
        for (int minute = 1; minute <= 60; minute++) {
            Instant now = start.plus(Duration.ofMinutes(minute));
            int due = 0;
            for (int id = 1; id <= slos; id++) {
                if (Schedule.passDue(id, QUARTER, now.minusSeconds(60), now)) {
                    runs[id]++;
                    due++;
                }
            }
            assertTrue(due <= slos / 5, due + " passes in one tick");
        }
        for (int id = 1; id <= slos; id++) {
            assertEquals(4, runs[id], "SLO " + id);
        }
    }

    @Test
    void aRestartDoesNotRunEveryPass() {
        Instant now = Instant.parse("2026-10-27T12:00:30Z");
        long due = IntStream.rangeClosed(1, 1000).filter(id -> Schedule.passDue(id, DAY, now.minusSeconds(60), now)).count();
        assertTrue(due <= 5, due + " daily passes in one tick");
        assertTrue(Schedule.passDue(1, DAY, null, now));
        assertTrue(Schedule.passDue(1, DAY, now.minus(Duration.ofHours(25)), now));
    }
}
