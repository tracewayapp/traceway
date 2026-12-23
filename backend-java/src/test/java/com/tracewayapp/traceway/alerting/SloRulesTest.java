package com.tracewayapp.traceway.alerting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.db.Db;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/** The scenarios of {@code slo_rules_sqlite_test.go} over a stand-in for the SLO tables. */
@ExtendWith(ClosesDatabases.class)
class SloRulesTest {
    private static final String BURN = "{\"sloId\":1,\"longWindowMinutes\":60,\"shortWindowMinutes\":5,\"burnRateThreshold\":6}";

    private TestServer server;
    private SloAlertSource previous;
    private long longGood;
    private long shortGood;
    private int sliceMinutes = 1;
    private boolean enabled = true;
    private Instant lastBucketAt = Instant.now();
    private Double budget;
    private final List<Duration> read = new ArrayList<>();

    @BeforeEach
    void start(@TempDir Path dir) throws Exception {
        server = new TestServer(dir, Map.of());
        previous = SloAlertSource.current();
        SloAlertSource.register(new SloAlertSource() {
            @Override
            public Optional<Slo> find(Handle tx, int sloId, UUID projectId) {
                return Optional.of(new Slo(sloId, projectId, "API", 99, 30, sliceMinutes, enabled, lastBucketAt, budget));
            }

            @Override
            public Sums windowSums(Slo slo, Duration length, Instant now) {
                read.add(length);
                return new Sums(read.size() % 2 == 1 ? longGood : shortGood, 100);
            }
        });
        burning(90, 90);
    }

    @AfterEach
    void restore() throws Exception {
        SloAlertSource.register(previous);
        TestServer.close();
    }

    /** Good events of a hundred, over the long and the short window. */
    private void burning(long good, long recentGood) {
        longGood = good;
        shortGood = recentGood;
    }

    private NotificationRule rule(String type, int cooldown, String config) {
        return server.rule(server.channel("slack", "{\"webhookUrl\":\"https://hooks.example/x\"}"), type, cooldown, config);
    }

    private String evaluate(NotificationRule rule) throws Exception {
        EvalResult result = TestServer.evaluate(rule, server.project);
        if (result.recovered() != null) {
            assertTrue(result.recovered().recovered());
            assertEquals(List.of(), result.messages());
            return "recovered " + result.recovered().severity();
        }
        return result.messages().isEmpty() ? "" : "fired " + result.messages().getFirst().severity();
    }

    private static boolean firing(NotificationRule rule) {
        return Db.<Boolean, RuntimeException>transaction(tx -> NotificationRuleStateRepository.get().find(tx, rule.id())
                .map(AlertModels.NotificationRuleState::firing).orElse(false));
    }

    @Test
    void firesOncePerEpisode() throws Exception {
        NotificationRule rule = rule("slo_burn_rate", 0, BURN);
        NotificationMessage msg = TestServer.evaluate(rule, server.project).messages().getFirst();
        assertEquals("warning", msg.severity());
        assertEquals("slo:1", msg.dedupToken());
        assertEquals("/slos/1", msg.url());
        assertTrue(firing(rule));
        assertEquals("", evaluate(rule));
        burning(90, 100);
        assertEquals("recovered info", evaluate(rule));
        assertFalse(firing(rule));
        assertEquals("", evaluate(rule));
        burning(80, 80);
        assertEquals("fired critical", evaluate(rule));
    }

    @Test
    void theShortWindowMustBurnTooAndCoversWholeSlices() throws Exception {
        NotificationRule rule = rule("slo_burn_rate", 0, BURN);
        burning(80, 100);
        assertEquals("", evaluate(rule));
        assertEquals(List.of(Duration.ofHours(1), Duration.ofMinutes(5)), read);
        read.clear();
        sliceMinutes = 60;
        burning(80, 80);
        assertEquals("fired critical", evaluate(rule));
        assertEquals(List.of(Duration.ofHours(1), Duration.ofHours(1)), read);
    }

    @Test
    void theCooldownDelaysTheNextEpisode() throws Exception {
        NotificationRule rule = rule("slo_burn_rate", 15, BURN);
        Cooldowns.recordFire(rule.id());
        assertEquals("", evaluate(rule));
        assertFalse(firing(rule));
        Cooldowns.clearRule(rule.id());
        assertEquals("fired warning", evaluate(rule));
    }

    @Test
    void aRecoveryNoticeIsNoFire() {
        NotificationRule rule = rule("slo_burn_rate", 15, BURN);
        Evaluator.evaluate();
        assertTrue(firing(rule));
        Cooldowns.clearRule(rule.id());
        burning(100, 100);
        Evaluator.evaluate();
        assertFalse(firing(rule));
        burning(90, 90);
        Evaluator.evaluate();
        assertTrue(firing(rule));
    }

    @Test
    void budgetRulesFireAndRecover() throws Exception {
        NotificationRule rule = rule("slo_budget_consumed", 0, "{\"sloId\":1,\"consumedPercent\":80}");
        budget = 15.0;
        assertEquals("fired warning", evaluate(rule));
        budget = 50.0;
        assertEquals("recovered info", evaluate(rule));
        budget = -100.0;
        assertEquals("fired critical", evaluate(rule));
        // A definition change clears the snapshot: the rule waits for the worker instead of sending a recovery.
        budget = null;
        lastBucketAt = null;
        assertEquals("", evaluate(rule));
        assertTrue(firing(rule));
        lastBucketAt = Instant.now();
        NotificationMessage recovery = TestServer.evaluate(rule, server.project).recovered();
        assertTrue(recovery.body().contains("no data") && !recovery.body().contains("100.0%"), recovery.body());
    }

    @Test
    void disablingTheSloEndsTheEpisode() throws Exception {
        NotificationRule rule = rule("slo_burn_rate", 0, BURN);
        assertEquals("fired warning", evaluate(rule));
        enabled = false;
        assertEquals("recovered info", evaluate(rule));
        assertEquals("", evaluate(rule));
    }

    @Test
    void anAlertThatCouldNotBeSentIsRetried() throws Exception {
        NotificationRule rule = server.rule(server.channel("escalation", "{\"policyId\":99}"), "slo_burn_rate", 0, BURN);
        Evaluator.evaluate();
        assertFalse(firing(rule));
        assertEquals("fired warning", evaluate(rule));
    }

    @Test
    void onlyOneInstanceRecordsATransition() {
        NotificationRule rule = rule("slo_burn_rate", 0, BURN);
        List<Boolean> changed = new ArrayList<>();
        for (boolean firing : new boolean[] {true, true, false, false}) {
            changed.add(Db.transaction(tx -> NotificationRuleStateRepository.get().transition(tx, rule.id(), firing, Instant.now())));
        }
        assertEquals(List.of(true, false, true, false), changed);
    }
}
