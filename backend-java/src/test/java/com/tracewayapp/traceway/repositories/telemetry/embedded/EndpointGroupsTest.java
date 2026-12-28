package com.tracewayapp.traceway.repositories.telemetry.embedded;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnEmbeddedStores;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.EndpointReads;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRepository;
import com.tracewayapp.traceway.repositories.telemetry.Percentiles;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@OnEmbeddedStores
class EndpointGroupsTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final Instant NOON = Instant.parse("2026-06-01T12:00:00Z");
    private static final Window WINDOW = new Window(PROJECT, NOON, NOON.plusSeconds(3600));
    private static final List<Integer> STATUSES = List.of(200, 204, 302, 399, 400, 404, 499, 500, 503);
    private static final long MILLISECOND = 1_000_000;
    private static final long OFFSET = 1200;

    /** In the order of their UTF-8, which is not the one of Java's characters. */
    private static final List<String> NAMES = List.of("GET /a", "GET /b", "POST /a", "POST /stream", "POST /\uFF5E", "POST /\uD83D\uDE00");

    private final Storage storage;
    private final List<Endpoint> requests = new ArrayList<>();
    private TelemetryDatabase database;
    private Parts parts;

    EndpointGroupsTest(Storage storage) {
        this.storage = storage;
    }

    @BeforeEach
    void open(@TempDir Path directory) {
        database = new TelemetryDatabase(directory, storage);
        parts = database.parts;
        Random random = new Random(7);
        for (int i = 0; i < 700; i++) {
            String name = NAMES.get(random.nextInt(NAMES.size()));
            long duration = random.nextInt(10) == 0 ? List.of(750L, 1500L, 750 + OFFSET, 1500 + OFFSET).get(random.nextInt(4)) * MILLISECOND
                    : random.nextLong(4000 * MILLISECOND);
            requests.add(request(PROJECT, name, duration, NOON.plusSeconds(random.nextInt(-300, 3900)).plusNanos(random.nextInt(1000) * 1000L),
                    STATUSES.get(random.nextInt(STATUSES.size())), name.endsWith("stream") && random.nextBoolean(), random.nextBoolean()));
        }
        parts.get(EndpointRepository.class).insert(requests);
        parts.get(EndpointRepository.class).insert(List.of(request(UUID.randomUUID(), "GET /other", 1, NOON, 200, false, true)));
        parts.get(EndpointReads.class).setSlowThreshold(PROJECT, "GET /b", OFFSET, "a report");
    }

    @AfterEach
    void close() {
        database.close();
    }

    private static Endpoint request(UUID project, String name, long duration, Instant at, int status, boolean stream, boolean root) {
        return new Endpoint(UUID.randomUUID(), project, name, duration, at, status, 0, "", Map.of(), "", "",
                UUID.randomUUID().toString().replace("-", ""), "00f067aa0ba902b7", "", stream, root);
    }

    private static long count(List<Endpoint> requests, Predicate<Endpoint> which) {
        return requests.stream().filter(which).count();
    }

    private void check(NameFilter filter, boolean streams, Predicate<Endpoint> wanted) {
        List<EndpointGroup> groups = parts.get(EndpointGroups.class).read(WINDOW, filter, streams).stream()
                .sorted(Comparator.comparing(group -> NAMES.indexOf(group.endpoint()))).toList();
        List<Endpoint> inRange = requests.stream().filter(wanted)
                .filter(it -> !it.recordedAt().isBefore(WINDOW.from()) && !it.recordedAt().isAfter(WINDOW.to())).toList();
        assertEquals(NAMES.stream().filter(name -> count(inRange, it -> it.endpoint().equals(name)) > 0).toList(),
                groups.stream().map(EndpointGroup::endpoint).toList());
        for (EndpointGroup group : groups) {
            List<Endpoint> own = inRange.stream().filter(it -> it.endpoint().equals(group.endpoint())).toList();
            long offset = group.endpoint().equals("GET /b") ? OFFSET : 0;
            long soon = (750 + offset) * MILLISECOND;
            long late = (1500 + offset) * MILLISECOND;
            double[] durations = own.stream().filter(it -> !it.isStream()).mapToDouble(Endpoint::duration).sorted().toArray();
            double[] percentiles = {Percentiles.of(durations, 0.5), Percentiles.of(durations, 0.95), Percentiles.of(durations, 0.99)};
            assertArrayEquals(percentiles, group.percentiles(), 1e-3, group.endpoint());
            assertEquals(own.stream().mapToLong(Endpoint::duration).average().orElseThrow(), group.avgDuration(), 1e-3);
            assertEquals(new EndpointGroup(group.endpoint(), own.size(), group.avgDuration(),
                    own.stream().map(Endpoint::recordedAt).max(Comparator.naturalOrder()).orElseThrow(), offset,
                    count(own, it -> it.statusCode() >= 500), count(own, it -> it.statusCode() >= 400 && it.statusCode() < 500),
                    count(own, it -> it.statusCode() < 500 && it.duration() <= soon),
                    count(own, it -> it.statusCode() < 500 && it.duration() > soon && it.duration() <= late),
                    count(own, it -> it.statusCode() >= 500 || it.duration() > late), count(own, Endpoint::isStream) > 0,
                    count(own, Endpoint::isRoot) > 0, count(own, it -> !it.isRoot()) > 0, group.percentiles()), group);
        }
    }

    @Test
    void addsUpTheRequestsOfEachEndpoint() {
        check(NameFilter.NONE, true, it -> true);
        check(NameFilter.NONE, false, it -> !it.isStream());
        check(new NameFilter("", "root", "post"), true, it -> it.isRoot() && it.endpoint().startsWith("POST "));
        check(new NameFilter("nothing", "", ""), true, it -> false);
    }

    @Test
    void sqliteListsThemInTheOrderOfTheirBytes() {
        if (storage == Storage.SQLITE) {
            assertEquals(NAMES, parts.get(EndpointGroups.class).read(WINDOW, NameFilter.NONE, true).stream().map(EndpointGroup::endpoint)
                    .toList());
        }
    }
}
