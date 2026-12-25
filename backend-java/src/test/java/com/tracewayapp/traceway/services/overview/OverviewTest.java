package com.tracewayapp.traceway.services.overview;

import com.tracewayapp.traceway.dto.overview.OverviewIssueResponse;
import com.tracewayapp.traceway.models.telemetry.IssueGroup;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OverviewTest {
    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    private static List<TimePoint> minutes(double... values) {
        return IntStream.range(0, values.length)
                .mapToObj(i -> new TimePoint(NOW.plusSeconds(60L * i), values[i])).toList();
    }

    @Test
    void ratesACounter() {
        assertEquals(100, Servers.counterRate(minutes(0, 1000, 7000)));
        assertEquals(0, Servers.counterRate(minutes(7000, 50)), "a counter that started over");
        assertNull(Servers.counterRate(minutes(42)));
    }

    @ParameterizedTest
    @CsvSource({"0, 0", "0.42, 42", "1, 100", "1.2, 1.2", "55, 55", "140, 100"})
    void readsAFractionAsAPercentage(double value, double percent) {
        assertEquals(percent, Servers.percent(value), 1e-9);
    }

    private static OverviewIssueResponse issue(String hash, long count, int lastSeen, long project) {
        return OverviewIssueResponse.of(new IssueGroup(hash, "", NOW.plusSeconds(lastSeen), NOW, count, null),
                new UUID(0, project), "");
    }

    private static List<String> sorted(String orderBy) {
        return Stream.of(issue("b", 5, 1, 1), issue("a", 5, 3, 2), issue("a", 5, 2, 1), issue("c", 9, 0, 1))
                .sorted(IssueOverviewService.order(orderBy))
                .map(issue -> issue.exceptionHash() + issue.projectId().getLeastSignificantBits()).toList();
    }

    @Test
    void ordersTiesByHashThenProject() {
        assertEquals(List.of("c1", "a1", "a2", "b1"), sorted("count"));
        assertEquals(List.of("a1", "a2", "b1", "c1"), sorted("count_asc"));
        assertEquals(List.of("a2", "a1", "b1", "c1"), sorted("last_seen"));
        assertEquals(List.of("a1", "a2", "b1", "c1"), sorted("first_seen"));
    }

    @Test
    void remembersAProjectThatFailed() {
        Partial partial = new Partial();
        assertEquals("read", partial.read("reading", "issues", "", () -> "read"));
        assertEquals(false, partial.isPartial());
        assertEquals("none", partial.read("reading", "issues", "none", () -> {
            throw new IllegalStateException("broken store");
        }));
        assertTrue(partial.isPartial());
    }
}
