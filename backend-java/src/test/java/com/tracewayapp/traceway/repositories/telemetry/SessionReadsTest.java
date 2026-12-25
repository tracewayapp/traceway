package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnEmbeddedStores;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.Session;
import com.tracewayapp.traceway.models.telemetry.SessionRecording;
import com.tracewayapp.traceway.models.telemetry.SessionUpsert;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The scenarios of {@code session_repository_test.go}. */
@OnEmbeddedStores
class SessionReadsTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final Page.Request FIRST = new Page.Request(1, 20);

    private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private final Storage storage;
    private TelemetryDatabase database;
    private Parts parts;

    SessionReadsTest(Storage storage) {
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

    private Instant ago(double minutes) {
        return now.minusMillis((long) (minutes * 60_000));
    }

    private static SessionUpsert session(UUID project, Instant start, Instant end, Map<String, String> attributes) {
        return new SessionUpsert(UUID.randomUUID(), project, start, end, end == null ? 0 : Duration.between(start, end).toNanos(),
                "192.0.2.1", attributes, "1.0", "web", "");
    }

    /** One session, ended after some minutes unless null, with segments ending so many minutes after its start. */
    private UUID recorded(double startedAgo, Double end, double... segments) {
        Instant start = ago(startedAgo);
        SessionUpsert session = session(PROJECT, start, end == null ? null : start.plusMillis((long) (end * 60_000)), Map.of());
        parts.get(SessionRepository.class).upsert(List.of(session));
        parts.get(SessionRecordingRepository.class).insert(IntStream.range(0, segments.length).mapToObj(i -> {
            Instant at = start.plusMillis((long) (segments[i] * 60_000));
            return new SessionRecording(UUID.randomUUID(), PROJECT, new UUID(0, 0), session.id(), i, "k" + i, at, at);
        }).toList());
        return session.id();
    }

    private record Expected(UUID id, double minutes, boolean ended, boolean recorded) {}

    /** SQL sorts by a copy of the rule {@link SessionEnd} applies to the rows. */
    @Test
    void sortsByTheDurationThatIsShown() {
        List<Expected> expected = List.of(
                new Expected(recorded(110, null, 62), 62, true, true),
                new Expected(recorded(100, 60d, 10, 59, 99), 60, true, true),
                new Expected(recorded(30, 14d, -2), 14, true, true),
                new Expected(recorded(60, null, 5, 10), 10, true, true),
                new Expected(recorded(10, null, 9), 9, false, true),
                new Expected(recorded(90, 60d, 5), 5, true, true),
                new Expected(recorded(40, 2d, 2.005), 2, true, true),
                new Expected(recorded(105, null, 8.0 / 60, 103), 8.0 / 60, true, true),
                new Expected(recorded(70, null), 0, false, false));
        Window window = new Window(PROJECT, ago(120), now);
        Page<Session> page = parts.get(SessionReads.class).list(window, "", List.of(), FIRST, new SortOrder("duration", "desc"));
        assertEquals(expected.size(), page.total());
        assertEquals(expected.stream().map(Expected::id).toList(), page.rows().stream().map(Session::id).toList());
        for (int i = 0; i < expected.size(); i++) {
            Session shown = page.rows().get(i);
            assertEquals(expected.get(i).minutes, shown.duration() / 60e9, 0.01);
            assertEquals(expected.get(i).ended, shown.endedAt() != null);
            assertEquals(expected.get(i).recorded, shown.hasRecording());
            assertEquals(shown, parts.get(SessionReads.class).find(PROJECT, shown.id(), shown.startedAt()).orElseThrow());
        }
        assertEquals(expected.reversed().stream().map(Expected::id).toList(), parts.get(SessionReads.class)
                .list(window, "", List.of(), FIRST, new SortOrder("duration", "asc")).rows().stream().map(Session::id).toList());
    }

    private static AttributeFilter equal(String key, String value) {
        return new AttributeFilter(key, value, false, false);
    }

    private long matching(String search, AttributeFilter... filters) {
        return parts.get(SessionReads.class).list(new Window(PROJECT, ago(60), now.plusSeconds(3600)), search, List.of(filters),
                new Page.Request(1, 1), new SortOrder("started_at", "desc")).total();
    }

    @Test
    void searchesAttributes() {
        String odd = "odd.\"key\\";
        SessionUpsert alice = session(PROJECT, now, null, Map.of("user.id", "u_42", "email", "Alice@Example.com", "tenant", "acme",
                "empty", "", odd, "literal%_value"));
        parts.get(SessionRepository.class).upsert(List.of(alice,
                session(PROJECT, now.plusSeconds(60), null, Map.of("user.id", "u_43", "email", "bob@example.com", "tenant", "other")),
                session(PROJECT, now.plusSeconds(120), null, Map.of()),
                session(UUID.randomUUID(), now, null, alice.attributes()), session(PROJECT, ago(1500), null, alice.attributes())));
        assertEquals(3, matching(""));
        assertEquals(1, matching(alice.id().toString()));
        assertEquals(1, matching(alice.id().toString().substring(0, 8)));
        assertEquals(1, matching("u_42"));
        assertEquals(1, matching("ALICE@EXAMPLE"));
        assertEquals(0, matching("nobody"));
        assertEquals(3, matching("192.0.2.1"));
        assertEquals(1, matching("", equal("user.id", "u_42")));
        assertEquals(0, matching("", equal("email", "alice@example.com")));
        assertEquals(1, matching("", new AttributeFilter("email", "ALICE@", false, true)));
        assertEquals(2, matching("", new AttributeFilter("user.id", "u_42", true, false)));
        assertEquals(1, matching("", new AttributeFilter("email", "EXAMPLE", true, true)));
        assertEquals(1, matching("", equal("empty", "")));
        assertEquals(2, matching("", new AttributeFilter("empty", "", true, false)));
        assertEquals(1, matching("", new AttributeFilter("empty", "", false, true)));
        assertEquals(1, matching("", equal(odd, "literal%_value")));
        assertEquals(1, matching("", new AttributeFilter(odd, "%_", false, true)));
        assertEquals(0, matching("", equal("' OR 1=1 --", "")));
        assertEquals(0, matching("", equal("user.id", "u_42"), equal("tenant", "other")));
        assertEquals(0, matching("bob", equal("tenant", "acme")));
    }

    @Test
    void aLateUpdateKeepsTheEndAndAnotherProjectChangesNothing() {
        SessionUpsert start = session(PROJECT, ago(30), null, Map.of("user.id", "anonymous"));
        SessionUpsert end = new SessionUpsert(start.id(), PROJECT, start.startedAt(), ago(25), Duration.ofMinutes(5).toNanos(), "",
                start.attributes(), "", "", "");
        SessionUpsert update = new SessionUpsert(start.id(), PROJECT, start.startedAt(), null, 0, "", Map.of("user.id", "u_42"), "",
                "", "");
        SessionUpsert attack = new SessionUpsert(start.id(), UUID.randomUUID(), start.startedAt(), ago(1), 1, "",
                Map.of("user.id", "attacker"), "6.6.6", "evil", "");
        List.of(start, end, update, attack).forEach(row -> parts.get(SessionRepository.class).upsert(List.of(row)));
        Session stored = parts.get(SessionReads.class).find(PROJECT, start.id(), start.startedAt()).orElseThrow();
        assertEquals(ago(25), stored.endedAt());
        assertEquals(Duration.ofMinutes(5).toNanos(), stored.duration());
        assertEquals(Map.of("user.id", "u_42"), stored.attributes());
        assertNull(parts.get(SessionReads.class).find(UUID.randomUUID(), start.id(), start.startedAt()).orElse(null));
    }
}
