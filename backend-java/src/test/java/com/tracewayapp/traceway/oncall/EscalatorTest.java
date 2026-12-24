package com.tracewayapp.traceway.oncall;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.alerting.ClosesDatabases;
import com.tracewayapp.traceway.alerting.NotificationMessage;
import com.tracewayapp.traceway.alerting.TestServer;
import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.oncall.OncallModels.EscalationPolicy;
import com.tracewayapp.traceway.oncall.OncallModels.OncallOverride;
import com.tracewayapp.traceway.oncall.OncallModels.OncallSchedule;
import com.tracewayapp.traceway.oncall.OncallModels.Page;
import com.tracewayapp.traceway.oncall.OncallModels.PageNotification;
import com.tracewayapp.traceway.oncall.OncallModels.Team;
import com.tracewayapp.traceway.oncall.OncallModels.UserContactMethod;
import com.tracewayapp.traceway.oncall.OncallModels.UserNotificationRule;
import com.tracewayapp.traceway.outbox.Drain;
import com.tracewayapp.traceway.outbox.Outbox;
import com.tracewayapp.traceway.outbox.OutboxDelivery;
import com.tracewayapp.traceway.outbox.OutboxRepository;
import com.tracewayapp.traceway.projects.ProjectRepository;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/** The scenarios of {@code escalator_test.go} and {@code rules_chain_test.go}. */
@ExtendWith(ClosesDatabases.class)
class EscalatorTest {
    private static final Map<String, String> TWILIO = Map.of("TWILIO_ACCOUNT_SID", "ACtest", "TWILIO_AUTH_TOKEN", "test-token",
            "TWILIO_FROM_NUMBER", "+15005550006");
    private static final String SMS = "{\"phoneNumber\":\"+12025550123\"}";

    private TestServer server;
    private Parts parts;
    private Db db;
    private Path directory;

    @BeforeEach
    void start(@TempDir Path dir) throws Exception {
        directory = dir;
        use(new TestServer(dir, Map.of()));
    }

    private void withTwilio() throws Exception {
        Path other = directory.resolve("twilio");
        other.toFile().mkdir();
        use(new TestServer(other, TWILIO));
    }

    private void use(TestServer started) {
        server = started;
        parts = started.parts;
        db = started.db;
    }

    private static String step(String type, int id, int delay) {
        return "{\"targets\":[{\"type\":\"" + type + "\",\"id\":" + id + "}],\"delayMinutes\":" + delay + "}";
    }

    private int policy(int repeat, String... steps) {
        Instant now = Instant.now();
        return db.transaction(tx -> parts.get(EscalationPolicyRepository.class).create(tx, new EscalationPolicy(0, server.organization,
                "policy-" + UUID.randomUUID(), new RawJson("{\"schemaVersion\":1,\"steps\":[" + String.join(",", steps)
                + "],\"repeatCount\":" + repeat + "}"), null, now, now)));
    }

    private int aliceThenBob(int repeat) {
        return policy(repeat, step("user", server.alice, 5), step("user", server.bob, 5));
    }

    private Page open(int policyId, String token, String severity) throws Exception {
        parts.get(Pager.class).openPage(new RawJson("{\"policyId\":" + policyId + "}"), new NotificationRuleWithChannel(1, server.project, 1,
                "Test rule", "new_error", new RawJson("{}"), true, 0, "", null, null, null, null, "On call", "escalation"),
                new NotificationMessage("Something broke", "It really broke", "", severity, "", "", "/issues/abc", "", null, false,
                        token));
        return db.transaction(tx -> parts.get(PageRepository.class).findUnresolvedByDedupKey(tx, "1|" + token)).orElseThrow();
    }

    private Page open(int policyId) throws Exception {
        return open(policyId, "/issues/abc", "critical");
    }

    private Page reload(Page page) {
        return db.transaction(tx -> parts.get(PageRepository.class).findById(tx, page.id())).orElseThrow();
    }

    private List<PageNotification> notifications(Page page) {
        return db.transaction(tx -> parts.get(PageNotificationRepository.class).findByPage(tx, page.id()));
    }

    private List<OutboxDelivery> queued(Page page) {
        return db.transaction(tx -> parts.get(OutboxRepository.class).findCancellable(tx, Outbox.pageCancelKey(page.id())));
    }

    private void tickAndDrain(Instant now) {
        parts.get(Escalator.class).tick(now);
        Instant wall = Instant.now();
        parts.get(Drain.class).drainOnce((now.isAfter(wall) ? now : wall).plusSeconds(2));
    }

    private int method(String type, String config, boolean enabled, boolean verified) {
        return db.transaction(tx -> parts.get(ContactMethodRepository.class).create(tx, new UserContactMethod(0, server.alice, type,
                new RawJson(config), enabled, verified, "", null, 0, Instant.now())));
    }

    /** Pairs of contact method id and delay. */
    private List<UserNotificationRule> chain(String urgency, int... steps) {
        List<UserNotificationRule> out = new ArrayList<>();
        for (int i = 0; i < steps.length; i += 2) {
            out.add(new UserNotificationRule(0, server.alice, urgency, i / 2, steps[i + 1], steps[i], Instant.now()));
        }
        return out;
    }

    private void highChain(int... steps) {
        store(chain(OncallModels.HIGH, steps));
    }

    private void store(List<UserNotificationRule> rules) {
        db.transaction(tx -> {
            parts.get(ContactMethodRepository.class).replaceRules(tx, server.alice, rules);
            return null;
        });
    }

    private Page pageAlice() throws Exception {
        Page page = open(policy(0, step("user", server.alice, 30)));
        parts.get(Escalator.class).tick(Instant.now());
        return page;
    }

    private List<String> targets(Page page) {
        return notifications(page).stream().map(PageNotification::targetDesc).toList();
    }

    private boolean acknowledge(Page page, int user, String via) {
        return db.transaction(tx -> parts.get(Pager.class).acknowledge(tx, page.id(), user, via, Instant.now()));
    }

    @Test
    void walksTheLevelsAndStops() throws Exception {
        Page page = open(aliceThenBob(0));
        Instant now = Instant.now();
        tickAndDrain(now);
        Page first = reload(page);
        assertEquals(0, first.escalationLevel());
        assertEquals(5, Math.round(Duration.between(now, first.nextEscalationAt()).toSeconds() / 60.0));
        PageNotification sent = notifications(page).getFirst();
        assertEquals("sent", sent.status(), sent.errorMsg());
        assertEquals(server.alice, sent.userId());
        assertEquals("email", sent.methodType());
        tickAndDrain(now.plus(Duration.ofMinutes(2)));
        assertEquals(1, notifications(page).size());
        tickAndDrain(now.plus(Duration.ofMinutes(6)));
        assertEquals(1, reload(page).escalationLevel());
        assertEquals(server.bob, notifications(page).get(1).userId());
        assertNull(reload(page).nextEscalationAt());
        tickAndDrain(now.plus(Duration.ofMinutes(12)));
        assertEquals("open", reload(page).status());
        assertEquals(2, notifications(page).size());
    }

    @Test
    void anIncidentStormStaysBoundedByThePolicy() throws Exception {
        int policy = aliceThenBob(1);
        Page page = open(policy);
        Instant start = Instant.now();
        for (int i = 0; i < 60; i++) {
            open(policy);
            tickAndDrain(start.plusSeconds(30L * i));
        }
        Page stormed = reload(page);
        assertEquals(61, stormed.eventCount());
        assertEquals(1, stormed.repeatIteration());
        assertNull(stormed.nextEscalationAt());
        assertEquals(List.of("sent", "sent", "sent", "sent"), notifications(page).stream().map(PageNotification::status).toList());
    }

    @Test
    void acknowledgingStopsEverythingQueued() throws Exception {
        Page page = open(aliceThenBob(0));
        parts.get(Escalator.class).tick(Instant.now());
        assertTrue(acknowledge(page, server.alice, "dashboard"));
        assertEquals("cancelled", notifications(page).getFirst().status());
        tickAndDrain(Instant.now().plus(Duration.ofMinutes(10)));
        assertEquals(List.of("cancelled"), notifications(page).stream().map(PageNotification::status).toList());
        assertFalse(acknowledge(page, server.bob, "dashboard"));
        assertEquals("dashboard", reload(page).acknowledgedVia());
    }

    @Test
    void aResolvedPageReleasesItsKey() throws Exception {
        int policy = aliceThenBob(0);
        Page page = open(policy);
        tickAndDrain(Instant.now());
        Page bumped = open(policy);
        assertEquals(page.id(), bumped.id());
        assertEquals(2, bumped.eventCount());
        assertEquals(0, bumped.escalationLevel());
        boolean resolved = db.transaction(tx -> parts.get(Pager.class).resolve(tx, page.id(), server.alice, Instant.now()));
        assertTrue(resolved);
        Page fresh = open(policy);
        assertNotEquals(page.id(), fresh.id());
        assertEquals(1, fresh.eventCount());
    }

    @Test
    void anOverridePagesOnlyThePersonCovering() throws Exception {
        Instant now = Instant.now();
        int schedule = db.transaction(tx -> {
            int team = parts.get(TeamRepository.class).create(tx, new Team(0, server.organization, "ops", "", now, now));
            int id = parts.get(ScheduleRepository.class).create(tx, new OncallSchedule(0, server.organization, team, "main", "", "UTC",
                    new RawJson("{\"schemaVersion\":1,\"layers\":[{\"id\":\"l1\",\"name\":\"Base\",\"rotationType\":\"daily\","
                            + "\"handoffTime\":\"09:00\",\"rotationStart\":\"2020-01-01\",\"userIds\":[" + server.alice + "]}]}"),
                    null, now, now));
            parts.get(ScheduleRepository.class).createOverride(tx, new OncallOverride(0, id, server.bob, now.minusSeconds(3600),
                    now.plusSeconds(3600), null, now));
            return id;
        });
        Page page = open(policy(0, step("schedule", schedule, 5)));
        parts.get(Escalator.class).tick(Instant.now());
        assertEquals(List.of(server.bob), notifications(page).stream().map(PageNotification::userId).toList());
    }

    @Test
    void skipsTargetsThatAreGone() throws Exception {
        Page page = open(policy(0, "{\"targets\":[{\"type\":\"schedule\",\"id\":9999},{\"type\":\"user\",\"id\":" + server.alice
                + "}],\"delayMinutes\":5}"));
        tickAndDrain(Instant.now());
        assertEquals(List.of(server.alice), notifications(page).stream().map(PageNotification::userId).toList());
    }

    @Test
    void runsTheChainInSteps() throws Exception {
        withTwilio();
        int email = method("email", "{}", true, true);
        int sms = method("sms", SMS, true, true);
        highChain(sms, 0, email, 5);
        Page page = pageAlice();
        List<PageNotification> rows = notifications(page);
        assertEquals(List.of("sms", "email"), rows.stream().map(PageNotification::methodType).toList());
        assertEquals(300, Duration.between(rows.get(0).scheduledFor(), rows.get(1).scheduledFor()).toSeconds());
        assertNotEquals(rows.get(0).ackTokenHash(), rows.get(1).ackTokenHash());
        OutboxDelivery later = queued(page).stream().filter(r -> r.adapterType().equals("email")).findFirst().orElseThrow();
        assertEquals(5, Math.round(Duration.between(Instant.now(), later.nextAttemptAt()).toSeconds() / 60.0));
        // The account email stands in for steps that cannot be used.
        assertEquals("low", Definitions.urgency("auto", "info"));
    }

    @Test
    void dropsUnusableStepsAndKeepsTheirSpacing() throws Exception {
        int disabled = method("email", "{\"email\":\"first@example.com\"}", false, true);
        int second = method("email", "{\"email\":\"second@example.com\"}", true, true);
        int third = method("email", "{\"email\":\"third@example.com\"}", true, true);
        highChain(disabled, 0, second, 15, third, 20);
        assertEquals(List.of("s***@example.com (email)", "t***@example.com (email), +5m"), targets(pageAlice()));
    }

    @Test
    void keepsAnIntentionalLeadingDelay() throws Exception {
        highChain(method("email", "{\"email\":\"first@example.com\"}", true, true), 10);
        assertEquals(List.of("f***@example.com (email), +10m"), targets(pageAlice()));
    }

    @Test
    void fallsBackToTheAccountEmail() throws Exception {
        // Without Twilio a verified number cannot be reached either.
        highChain(method("email", "{}", false, true), 0, method("sms", SMS, true, false), 5, method("sms", SMS, true, true), 6);
        assertEquals(List.of("alice@example.com (email)"), targets(pageAlice()));
    }

    @Test
    void clampsLongTargets() throws Exception {
        highChain(method("email", "{\"email\":\"" + "a".repeat(400) + "@" + "b".repeat(400) + ".com\"}", true, true), 0);
        assertTrue(targets(pageAlice()).getFirst().length() <= 300);
    }

    @Test
    void severityPicksTheChain() throws Exception {
        int high = method("email", "{\"email\":\"high@example.com\"}", true, true);
        int low = method("email", "{\"email\":\"low@example.com\"}", true, true);
        List<UserNotificationRule> both = chain(OncallModels.HIGH, high, 0);
        both.addAll(chain(OncallModels.LOW, low, 0));
        store(both);
        Page page = open(policy(0, step("user", server.alice, 30)), "w", "warning");
        assertEquals("low", page.urgency());
        parts.get(Escalator.class).tick(Instant.now());
        assertEquals(List.of("l***@example.com (email)"), targets(page));
        String[][] cases = {{"", "critical", "high"}, {"", "", "high"}, {"", "warning", "low"}, {"", "info", "low"},
                {"auto", "critical", "high"}, {"high", "info", "high"}, {"low", "critical", "low"}, {"junk", "critical", "high"}};
        for (String[] c : cases) {
            assertEquals(c[2], Definitions.urgency(c[0], c[1]));
        }
    }

    @Test
    void theAckLinkIdentifiesItsRecipient() throws Exception {
        Page page = pageAlice();
        String url = GoJson.decode(queued(page).getFirst().message().text().getBytes(), NotificationMessage.class).url();
        String token = url.substring(url.lastIndexOf('/') + 1);
        assertTrue(token.startsWith("twk_"));
        PageNotification delivery = db.transaction(tx ->
                parts.get(PageNotificationRepository.class).findByAckTokenHash(tx, AuthTokens.hash(token))).orElseThrow();
        assertEquals(server.alice, delivery.userId());
        assertTrue(acknowledge(page, delivery.userId(), "link"));
        assertEquals("link", reload(page).acknowledgedVia());
        assertEquals(server.alice, reload(page).acknowledgedBy());
        assertTrue(db.transaction(tx -> parts.get(PageNotificationRepository.class).findByAckTokenHash(tx, "")).isEmpty());
    }

    @Test
    void refusesUnusablePolicies() throws Exception {
        String user = step("user", server.alice, 5);
        List<String> bad = List.of("{\"steps\":[],\"repeatCount\":0}", "{\"steps\":[{\"targets\":[],\"delayMinutes\":5}]}",
                "{\"steps\":[" + step("user", server.alice, 0) + "]}", "{\"steps\":[" + user + "],\"repeatCount\":99}",
                "{\"steps\":[" + step("pigeon", 1, 5) + "]}", "{\"steps\":[" + step("user", 424242, 5) + "]}",
                "{\"steps\":[" + step("schedule", 424242, 5) + "]}", "{\"steps\":[" + user + "],\"urgency\":\"shout\"}");
        for (String json : bad) {
            assertThrows(InvalidException.class, () -> valid(json), json);
        }
        valid("{\"steps\":[" + user + "],\"urgency\":\"high\",\"repeatCount\":1}");

        UUID other = db.transaction(tx -> parts.get(ProjectRepository.class).createWithOrganization(tx, "other", "gin",
                parts.get(OrganizationRepository.class).create(tx, "Other", "UTC").id()).id());
        assertThrows(Exception.class, () -> parts.get(Pager.class).openTestPage(aliceThenBob(0), other, 1, "x"));
    }

    private void valid(String json) throws Exception {
        db.transaction(tx -> parts.get(Definitions.class).validPolicy(tx, server.organization, new RawJson(json)));
    }
}
