package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.app.bindings.MonitorDatabase;
import com.tracewayapp.traceway.models.synthetics.CheckResult;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class CheckResultRepositoryTest {
    private static CheckResult result(MonitorDatabase db, int run, Instant at, String status, double latency) {
        return new CheckResult(db.project, 3, run, "http", at, at, status, latency, 200, "", "embedded", "", "", -1);
    }

    @Test
    void countsResultsInTheFirstSecondOfARange(@TempDir Path dir) {
        try (MonitorDatabase db = new MonitorDatabase(dir)) {
            CheckResultRepository results = db.parts.get(CheckResultRepository.class);
            Instant from = Instant.now().truncatedTo(ChronoUnit.MINUTES).minusSeconds(600);
            Instant to = from.plusSeconds(60);
            results.insert(result(db, 1, from.plusMillis(500), "down", 10), Duration.ofSeconds(5));
            results.insert(result(db, 2, from.plusSeconds(30), "up", 30), Duration.ofSeconds(5));
            results.insert(result(db, 3, from.plusSeconds(40), "missed", 0), Duration.ofSeconds(5));

            assertEquals(3, results.seriesByCheck(db.project, 3, from, to, 1).stream().mapToLong(CheckResult.SeriesPoint::total).sum());
            assertEquals(new CheckResult.Aggregates(3, 1, 1, 1, 20), results.aggregatesByProject(db.project, from, to).get(3));
            CheckResultRepository.Page page = results.findByCheck(db.project, 3, from, to, "", 2, 0);
            assertEquals(3, page.total());
            assertEquals(List.of(3, 2), page.entries().stream().map(CheckResult.Entry::runId).toList());
            assertEquals(1, results.findByCheck(db.project, 3, from, to, "down", 10, 0).total());
        }
    }
}
