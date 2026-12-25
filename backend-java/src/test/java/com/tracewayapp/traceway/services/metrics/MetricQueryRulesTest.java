package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.dto.metrics.MetricQueryItem;
import com.tracewayapp.traceway.dto.metrics.MetricQueryRequest;
import com.tracewayapp.traceway.error.ApiException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricQueryRulesTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final int MAX_BUCKETS = 2000;

    private static MetricQueryRequest request(int queries, Map<String, String> filters, Instant from, Instant to, int minutes) {
        MetricQueryItem item = new MetricQueryItem("", false, "", "cpu", "", filters, "", null);
        return new MetricQueryRequest(Collections.nCopies(queries, item), from, to, minutes, false);
    }

    private static MetricQueryRequest range(Duration length) {
        return request(1, null, START, START.plus(length), 0);
    }

    private static void refused(MetricQueryRequest request) {
        assertThrows(ApiException.class, () -> MetricQueryRules.checked(request));
    }

    @Test
    void noRangeHasMoreThanTheCap() {
        for (int minutes = 1; minutes <= 20_000; minutes++) {
            int bucket = 60 * ChartIntervals.smallest(Duration.ofMinutes(minutes), MAX_BUCKETS);
            for (int offset : List.of(0, 1, 17, 31, 59, bucket - 1)) {
                int buckets = (offset + 60 * minutes) / bucket - offset / bucket + 1;
                assertTrue(buckets <= MAX_BUCKETS, minutes + " minutes: " + buckets);
            }
        }
    }

    @Test
    void settlesTheBucketOfAnAcceptedRange() {
        for (Duration length : List.of(Duration.ZERO, Duration.ofHours(1), MetricQueryRules.MAX_RANGE)) {
            assertTrue(MetricQueryRules.checked(range(length)).intervalMinutes() >= 1);
        }
    }

    @Test
    void refusesWhatIsOutOfBounds() {
        refused(range(Duration.ofHours(-1)));
        refused(range(MetricQueryRules.MAX_RANGE.plusHours(1)));
        refused(request(1, null, Instant.parse("0001-01-01T00:00:00Z"), Instant.parse("9999-01-01T00:00:00Z"), 0));
        refused(request(51, null, START, START.plusSeconds(3600), 0));
        refused(request(1, null, START, START.plusSeconds(3600), 366 * 24 * 60 + 1));
        Map<String, String> filters = IntStream.rangeClosed(0, MetricQueryRules.MAX_TAG_FILTERS).boxed()
                .collect(Collectors.toMap(i -> "k" + i, i -> "v"));
        refused(request(1, filters, START, START.plusSeconds(3600), 0));
    }
}
