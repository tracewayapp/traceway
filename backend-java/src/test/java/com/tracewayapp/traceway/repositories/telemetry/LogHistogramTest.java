package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.LogLevelCounts;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The scenarios of {@code shared/log_histogram_test.go}. */
class LogHistogramTest {
    private static final Instant TEN = Instant.parse("2026-03-01T10:00:00Z");

    @ParameterizedTest
    @CsvSource({"PT30M, 30", "PT1H, 60", "P1D, 1800", "P7D, 10800", "P90D, 172800"})
    void picksARoundStepWithinTheBudget(Duration span, long step) {
        assertEquals(step, LogHistogram.step(TEN, TEN.plus(span), LogHistogram.buckets(0)));
        assertTrue(LogHistogram.lay(TEN, TEN.plus(span), step, List.of()).size() <= LogHistogram.buckets(0));
    }

    @Test
    void fallsBackToWholeDays() {
        Instant to = TEN.plus(Duration.ofDays(730));
        long step = LogHistogram.step(TEN, to, 60);
        assertEquals(0, step % 86400);
        assertTrue(LogHistogram.lay(TEN, to, step, List.of()).size() <= 60);
    }

    @Test
    void fillsGapsAndDropsRowsOutsideTheRange() {
        long first = TEN.getEpochSecond();
        List<LogLevelCounts> buckets = LogHistogram.lay(TEN.plusSeconds(30), TEN.plusMillis(299_999), 60, List.of(
                new LogHistogram.Counted(first, 5, 2), new LogHistogram.Counted(first, 3, 5),
                new LogHistogram.Counted(first + 180, 4, 1), new LogHistogram.Counted(first + 180, 0, 3),
                new LogHistogram.Counted(first + 600, 3, 9), new LogHistogram.Counted(first - 60, 3, 9)));
        assertEquals(5, buckets.size());
        assertEquals(new LogLevelCounts(TEN, 0, 2, 0, 5, 0, 0, 0), buckets.getFirst());
        assertEquals(new LogLevelCounts(TEN.plusSeconds(180), 0, 0, 1, 0, 0, 0, 3), buckets.get(3));
        assertEquals(11, buckets.stream().mapToLong(LogLevelCounts::total).sum());
    }
}
