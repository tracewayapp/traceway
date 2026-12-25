package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnEmbeddedStores;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.models.telemetry.VisitorPaths;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@OnEmbeddedStores
class VisitorPathsTest {
    private static final int DEFAULT_STEPS = 5;
    private static final String EVENT = VisitorPathQuery.EVENT_NAME;

    private final UUID project = UUID.randomUUID();
    private final Instant from = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(3600);
    private final Instant to = from.plusSeconds(1800);
    private final List<LogRecord> logs = new ArrayList<>();
    private final Storage storage;
    private TelemetryDatabase database;
    private Parts parts;

    VisitorPathsTest(Storage storage) {
        this.storage = storage;
    }

    @BeforeEach
    void open(@TempDir Path dir) {
        database = new TelemetryDatabase(dir, storage);
        parts = database.parts;
    }

    @AfterEach
    void close() {
        database.close();
    }

    private static String session() {
        return UUID.randomUUID().toString();
    }

    private void event(UUID owner, String session, String name, String route, int second) {
        logs.add(TelemetryDatabase.event(owner, session, name, from.plusSeconds(second),
                Map.of("http.route", route, "user.id", "same-visitor")));
    }

    private void pages(String session, Object... routesAndSeconds) {
        for (int i = 0; i < routesAndSeconds.length; i += 2) {
            event(project, session, "page_view", (String) routesAndSeconds[i], (int) routesAndSeconds[i + 1]);
        }
    }

    private void user(String session, String user, String name, String route, int second) {
        Map<String, String> attributes = new TreeMap<>(Map.of("user.id", user));
        if (!route.isEmpty()) {
            attributes.put("http.route", route);
        }
        logs.add(TelemetryDatabase.event(project, session, name, from.plusSeconds(second), attributes));
    }

    private void store() {
        parts.get(LogRecordRepository.class).insert(logs);
    }

    private VisitorPaths read(int steps, VisitorPathQuery.Suggest suggest, AttributeFilter... filters) {
        return parts.get(LogReads.class).visitorPaths(new VisitorPathQuery(project, from, to, List.of(filters), steps, suggest));
    }

    private static AttributeFilter equal(String key, String value) {
        return new AttributeFilter(key, value, false, false);
    }

    private static String name(VisitorPaths.Node node) {
        return node.step() + ":" + (node.kind().equals("route") ? node.route() : node.kind());
    }

    @Test
    void countsTheMovesBetweenRoutes() {
        String first = session();
        String second = session();
        String third = session();
        String carriedOver = session();
        String startedEarlier = session();
        String comesBack = session();
        pages(first, "/catalog", 12, "/", 0, "/item/:id", 17, "/catalog", 21, "/checkout", 24, "/thanks", 28);
        pages(second, "/search", 13, "/", 1);
        event(project, first, "session.end", "", 60);
        event(project, second, "session.end", "", 60);
        pages(third, "/", 0, "/catalog", 13, "/item/:id", 14, "/checkout", 22);
        event(project, third, "session.end", "", 1800);
        pages(carriedOver, "/prior", -1, "/in-range", 10);
        event(project, startedEarlier, "session.start", "", -3600);
        pages(startedEarlier, "/in-range", 25);
        pages(comesBack, "/campaign", 2, "/offer", 4);
        event(project, comesBack, "session.end", "", 3);
        pages(session(), "/after", 1800);
        pages("", "/missing-session", 0);
        pages(session(), "", 0);
        event(project, first, "browser.navigation", "/native-navigation", 0);
        event(UUID.randomUUID(), first, "page_view", "/other-project", -1);
        event(project, first, "purchase", "", 29);
        event(project, first, "purchase", "", 30);
        event(project, second, "purchase", "", -1);
        event(project, second, "Purchase", "", 15);
        event(project, second, "purchase", "", 1800);
        event(UUID.randomUUID(), third, "purchase", "", 25);
        event(project, carriedOver, "purchase", "", 15);
        event(project, session(), "purchase", "", 0);
        store();

        VisitorPaths paths = read(DEFAULT_STEPS, null);
        assertEquals(4, paths.sessions());
        Map<String, Integer> moves = new TreeMap<>();
        paths.links().forEach(link -> moves.put(name(paths.nodes().get(link.source())) + " " + name(paths.nodes().get(link.target())),
                link.sessions()));
        assertEquals(new TreeMap<>(Map.of("1:/ 2:/catalog", 2, "1:/ 2:/search", 1, "1:/campaign 2:/offer", 1,
                "2:/catalog 3:/item/:id", 2, "2:/search 3:exit", 1, "3:/item/:id 4:/catalog", 1, "3:/item/:id 4:/checkout", 1,
                "4:/catalog 5:/checkout", 1)), moves);

        VisitorPaths bought = read(DEFAULT_STEPS, null, equal(EVENT, "purchase"));
        assertEquals(List.of("1:/", "2:/catalog", "3:/item/:id", "4:/catalog", "5:/checkout"),
                bought.nodes().stream().map(VisitorPathsTest::name).toList());
        assertEquals(4, bought.links().size());
        assertEquals(new VisitorPaths(0, List.of(), List.of(), null), read(DEFAULT_STEPS, null, equal(EVENT, "missing")));
    }

    @Test
    void groupsRareRoutes() {
        for (int i = 0; i < 8; i++) {
            pages(session(), "/0-" + i, 0, "/1-" + i, 1);
        }
        store();
        VisitorPaths paths = read(DEFAULT_STEPS, null);
        assertEquals(List.of(8, 14, 7), List.of(paths.sessions(), paths.nodes().size(), paths.links().size()));
        assertEquals(new VisitorPaths.Node(1, "other", "", 2), paths.nodes().get(6));
        assertEquals(new VisitorPaths.Node(2, "other", "", 2), paths.nodes().get(13));
        assertEquals(new VisitorPaths.Link(6, 13, 2), paths.links().get(6));
        assertEquals(8, paths.links().stream().mapToInt(VisitorPaths.Link::sessions).sum());
    }

    @Test
    void suggestsFromTheFilteredSessions() {
        String buyer = session();
        String sameUser = session();
        String other = session();
        for (int i = 1; i <= 15; i++) {
            user(buyer, "buyer-1", "page_view", "/step-" + i, i);
        }
        user(buyer, "buyer-1", "add_to_cart", "", 11);
        user(buyer, "buyer-1", "purchase", "", 16);
        user(buyer, "buyer-1", "session.end", "", 18);
        user(sameUser, "buyer-1", "page_view", "/home", 2);
        user(sameUser, "buyer-1", "refund", "", 3);
        user(other, "buyer-2", "page_view", "/home", 3);
        user(other, "buyer-2", "profile_updated", "", 5);
        store();
        AttributeFilter byUser = equal("user.id", "buyer-1");

        List<String> keys = read(DEFAULT_STEPS, new VisitorPathQuery.Suggest("", ""), byUser).suggestions();
        assertFalse(keys.contains("user.id"));
        assertTrue(keys.containsAll(List.of(EVENT, "http.route")), keys.toString());
        List<String> events = read(DEFAULT_STEPS, new VisitorPathQuery.Suggest(EVENT, ""), byUser).suggestions();
        assertTrue(events.containsAll(List.of("purchase", "refund")) && !events.contains("profile_updated"), events.toString());
        assertEquals(List.of("purchase"), read(DEFAULT_STEPS, new VisitorPathQuery.Suggest(EVENT, "pur"), byUser).suggestions());
        List<String> left = read(DEFAULT_STEPS, new VisitorPathQuery.Suggest(EVENT, ""), byUser,
                equal(EVENT, "purchase")).suggestions();
        assertTrue(left.contains("add_to_cart") && !left.contains("purchase") && !left.contains("refund"), left.toString());

        AttributeFilter[] both = {byUser, equal(EVENT, "purchase"), equal(EVENT, "add_to_cart")};
        assertEquals("/step-10", read(10, null, both).nodes().getLast().route());
        VisitorPaths all = read(Integer.MAX_VALUE, null, both);
        assertEquals(List.of(16, 15), List.of(all.nodes().size(), all.links().size()));
        assertEquals("exit", all.nodes().getLast().kind());
        assertEquals(0, read(10, null, byUser, equal(EVENT, "purchase"), equal(EVENT, "refund")).sessions(),
                "events of separate sessions do not match together");
    }

    private void attributes(String session, String name, Map<String, String> attributes) {
        logs.add(TelemetryDatabase.event(project, session, name, from.plusSeconds(logs.size()), attributes));
    }

    private void expect(AttributeFilter filter, String... entries) {
        VisitorPaths paths = read(DEFAULT_STEPS, null, filter);
        assertEquals(List.of(entries), paths.nodes().stream().map(VisitorPaths.Node::route).toList(), filter.toString());
        assertEquals(entries.length, paths.sessions());
    }

    @Test
    void comparesAttributes() {
        String buyer = session();
        String prospect = session();
        attributes(buyer, "page_view", Map.of("http.route", "/buyer", "user.id", "alice"));
        attributes(buyer, "add_to_cart", Map.of("user.id", "bob_1"));
        attributes(buyer, "purchase", Map.of());
        attributes(prospect, "page_view", Map.of("http.route", "/prospect", "user.id", "BOB"));
        attributes(prospect, "Purchase_pending", Map.of());
        attributes(session(), "page_view", Map.of("http.route", "/anonymous", "cohort", ""));
        store();
        expect(equal("user.id", "bob"));
        expect(new AttributeFilter("user.id", "alice", true, false), "/anonymous", "/prospect");
        expect(new AttributeFilter("user.id", "BOB", false, true), "/buyer", "/prospect");
        expect(new AttributeFilter("user.id", "_", false, true), "/buyer");
        expect(new AttributeFilter("user.id", "AL", true, true), "/anonymous", "/prospect");
        expect(new AttributeFilter(EVENT, "purchase", true, false), "/anonymous", "/prospect");
        expect(new AttributeFilter(EVENT, "PURCHASE", false, true), "/buyer", "/prospect");
        expect(new AttributeFilter(EVENT, "PURCHASE", true, true), "/anonymous");
        expect(equal("cohort", ""), "/anonymous");
        assertEquals(List.of("BOB"), read(DEFAULT_STEPS, new VisitorPathQuery.Suggest("user.id", ""),
                new AttributeFilter(EVENT, "purchase", false, true), new AttributeFilter(EVENT, "purchase", true, false)).suggestions());
    }
}
