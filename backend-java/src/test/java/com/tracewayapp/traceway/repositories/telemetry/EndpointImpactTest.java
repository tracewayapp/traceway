package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnTelemetryStores;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.EndpointStats;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ClickHouse cuts a page in the order of a score it computes itself, and the page shows the score computed here. */
@OnTelemetryStores
class EndpointImpactTest {
    private static final Page.Request ALL = new Page.Request(1, 100);

    private final UUID project = UUID.randomUUID();
    private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private final Window window = new Window(project, now.minusSeconds(3600), now.plusSeconds(3600));
    private final List<Endpoint> requests = new ArrayList<>();
    private final Storage storage;
    private TelemetryDatabase database;
    private EndpointReads reads;

    EndpointImpactTest(Storage storage) {
        this.storage = storage;
    }

    @BeforeEach
    void open(@TempDir Path dir) {
        database = new TelemetryDatabase(dir, storage);
        reads = database.parts.get(EndpointReads.class);
    }

    @AfterEach
    void close() {
        database.close();
    }

    private void requests(String endpoint, int count, int status, long millis, boolean stream) {
        for (int i = 0; i < count; i++) {
            int id = requests.size() + 1;
            requests.add(new Endpoint(UUID.randomUUID(), project, endpoint, millis * 1_000_000, now, status, 0, "", Map.of(), "",
                    "", "%032x".formatted(id), "%016x".formatted(id), "", stream, true));
        }
    }

    private List<EndpointStats> sorted(String by, String direction, Page.Request page) {
        return reads.grouped(window, NameFilter.NONE, page, new SortOrder(by, direction)).rows();
    }

    @Test
    void theOrderIsThatOfTheScoresShown() {
        requests("GET /healthy", 200, 200, 20, false);
        requests("GET /tolerable", 100, 200, 1_000, false);
        requests("GET /sometimes-tolerable", 90, 200, 20, false);
        requests("GET /sometimes-tolerable", 10, 200, 1_000, false);
        requests("GET /slow", 90, 200, 20, false);
        requests("GET /slow", 10, 200, 7_000, false);
        requests("GET /slower", 97, 200, 20, false);
        requests("GET /slower", 3, 200, 9_000, false);
        requests("GET /failing", 60, 200, 20, false);
        requests("GET /failing", 40, 500, 20, false);
        requests("GET /often", 930, 200, 20, false);
        requests("GET /often", 70, 500, 20, false);
        requests("GET /missing", 70, 200, 20, false);
        requests("GET /missing", 30, 404, 20, false);
        requests("UNMATCHED", 100, 404, 20, false);
        requests("GET /moved", 100, 200, 9_000, false);
        requests("GET /stream", 85, 200, 60_000, true);
        requests("GET /stream", 15, 503, 60_000, true);
        requests("GET /quiet-stream", 50, 200, 60_000, true);
        database.parts.get(EndpointRepository.class).insert(requests);
        reads.setSlowThreshold(project, "GET /moved", 9_500, "a report");

        List<EndpointStats> worstFirst = sorted("impact", "desc", ALL);
        assertEquals(12, worstFirst.size());
        List<Double> scores = scores(worstFirst);
        assertEquals(scores.stream().sorted(Comparator.reverseOrder()).toList(), scores);
        assertEquals(scores.reversed(), scores(sorted("impact", "asc", ALL)));
        assertTrue(scores.stream().distinct().count() >= 5, scores.toString());
        assertEquals(scores.subList(0, 4), scores(sorted("impact", "desc", new Page.Request(1, 4))));
        for (String column : List.of("count", "p50_duration", "p99_duration", "avg_duration", "last_seen")) {
            assertEquals(byName(worstFirst), byName(sorted(column, "desc", ALL)), column);
        }
    }

    /** They are only counted when the page does not show them all. */
    @Test
    void theTotalIsThatOfAllPages() {
        for (String endpoint : List.of("GET /a", "GET /b", "GET /c")) {
            requests(endpoint, 2, 200, 20, false);
        }
        requests("GET /c", 1, 200, 60_000, true);
        database.parts.get(EndpointRepository.class).insert(requests);
        for (Page.Request page : List.of(ALL, new Page.Request(1, 2), new Page.Request(2, 2), new Page.Request(3, 2),
                new Page.Request(1, 4))) {
            long total = reads.grouped(window, NameFilter.NONE, page, new SortOrder("count", "desc")).total();
            assertEquals(3, total, page.toString());
        }
    }

    private static List<Double> scores(List<EndpointStats> stats) {
        return stats.stream().map(EndpointStats::impact).toList();
    }

    private static List<EndpointStats> byName(List<EndpointStats> stats) {
        return stats.stream().sorted(Comparator.comparing(EndpointStats::endpoint)).toList();
    }
}
