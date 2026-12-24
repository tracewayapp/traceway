package com.tracewayapp.traceway.alerting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleFiring;
import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/** The scenarios of {@code metric_series_sqlite_test.go}. */
@ExtendWith(ClosesDatabases.class)
class MetricSeriesTest {
    private static final String RUINS = "radius.freshness{site=RUINS}";
    private static final Duration SILENT = Duration.ofMinutes(61);

    private TestServer server;
    private Parts parts;
    private Db db;
    private int channel;
    private NotificationRule rule;

    @BeforeEach
    void start(@TempDir Path dir) throws Exception {
        server = new TestServer(dir, Map.of());
        parts = server.parts;
        db = server.db;
        channel = server.channel("slack", "{\"webhookUrl\":\"https://hooks.example.com/x\"}");
        rule = rule("last", "[\"site\"]");
    }

    private NotificationRule rule(String aggregation, String groupBy) {
        return server.rule(channel, "metric_threshold", 30, "{\"metricName\":\"radius.freshness\",\"aggregation\":\""
                + aggregation + "\",\"operator\":\"gt\",\"thresholdValue\":900,\"lookbackMinutes\":5,\"groupBy\":" + groupBy + "}");
    }

    private void insert(double value, String tags, int minutesAgo) {
        db.telemetry().useHandle(h -> h.execute("INSERT INTO metric_points (project_id, name, value, tags, recorded_at)"
                + " VALUES (?, ?, ?, ?, ?)", server.project.toString(), "radius.freshness", value, tags,
                GoJson.formatTime(Instant.now().minus(Duration.ofMinutes(minutesAgo)))));
    }

    private void report(String site, double value, int minutesAgo) {
        insert(value, "{\"site\":\"" + site + "\"}", minutesAgo);
    }

    private void stopReporting(String site) {
        db.telemetry().useHandle(h -> h.execute("DELETE FROM metric_points WHERE tags = ?", "{\"site\":\"" + site + "\"}"));
    }

    private List<NotificationMessage> evaluate() throws Exception {
        return evaluate(rule);
    }

    private List<NotificationMessage> evaluate(NotificationRule r) throws Exception {
        server.evaluate(r, server.project);
        return server.takeQueued();
    }

    private NotificationRuleFiring firing(String token) {
        return db.transaction(tx -> parts.get(NotificationRuleFiringRepository.class).findByRule(tx, rule.id())).stream()
                .filter(f -> f.token().equals(token)).findFirst().orElse(null);
    }

    private void set(String column, Duration ago) {
        db.transaction(tx -> tx.createUpdate("UPDATE notification_rule_firing SET " + column + " = :at WHERE rule_id = :id")
                .bind("at", Instant.now().minus(ago)).bind("id", rule.id()).execute());
    }

    @Test
    void sendsOneRecoveryPerAlertedSeries() throws Exception {
        report("RUINS", 22166, 2);
        report("HILL", 30, 2);
        List<NotificationMessage> alert = evaluate();
        assertEquals(1, alert.size());
        assertEquals(List.of(), evaluate());
        report("RUINS", 100, 1);
        List<NotificationMessage> recovery = evaluate();
        assertEquals(1, recovery.size());
        NotificationMessage m = recovery.getFirst();
        assertEquals("[HS API] Metric radius.freshness{site=RUINS} recovered: 100.00 (threshold: gt 900.00)", m.subject());
        assertTrue(m.recovered());
        assertEquals("info", m.severity());
        assertEquals(List.of(), evaluate());
    }

    @Test
    void openAlertsSurviveARestart() throws Exception {
        report("RUINS", 22166, 2);
        assertEquals(1, evaluate().size());
        parts.get(Cooldowns.class).clearRule(rule.id());
        assertEquals(List.of(), evaluate());
        set("last_notified_at", Duration.ofMinutes(31));
        parts.get(Cooldowns.class).clearRule(rule.id());
        assertEquals(1, evaluate().size());
        assertTrue(Duration.between(firing(RUINS).notifiedAt(), Instant.now()).toSeconds() < 60);
        report("RUINS", 100, 1);
        parts.get(Cooldowns.class).clearRule(rule.id());
        assertTrue(evaluate().getFirst().recovered());
    }

    @Test
    void aSeriesSilentForAnHourIsClosed() throws Exception {
        report("RUINS", 22166, 2);
        report("HILL", 30, 2);
        assertEquals(1, evaluate().size());
        stopReporting("RUINS");
        assertEquals(List.of(), evaluate());
        assertNotNull(firing(RUINS).silentSince());
        set("silent_since", SILENT);
        NotificationMessage m = evaluate().getFirst();
        assertEquals("[HS API] Metric radius.freshness{site=RUINS} stopped reporting, alert closed", m.subject());
        assertTrue(m.recovered());
        assertNull(firing(RUINS));
    }

    @Test
    void breachingAgainEndsTheSilence() throws Exception {
        report("RUINS", 22166, 2);
        report("HILL", 30, 2);
        evaluate();
        stopReporting("RUINS");
        evaluate();
        report("RUINS", 30000, 1);
        assertEquals(List.of(), evaluate());
        assertNull(firing(RUINS).silentSince());
    }

    @Test
    void anOutageOfTheWholeMetricClosesNothing() throws Exception {
        report("RUINS", 22166, 2);
        evaluate();
        set("silent_since", SILENT);
        stopReporting("RUINS");
        assertEquals(List.of(), evaluate());
        assertNotNull(firing(RUINS));
    }

    private List<NotificationMessage> scan(double threshold, double[] values, boolean truncated) throws Exception {
        MetricSeries.Config cfg = MetricSeries.Config.parse(new RawJson("{\"metricName\":\"radius.freshness\",\"operator\":\"gt\","
                + "\"thresholdValue\":" + threshold + ",\"groupBy\":[\"site\"]}"));
        parts.get(MetricSeries.class).evaluate(rule, cfg, new MetricSeries.Scan(IntStream.range(0, values.length)
                .mapToObj(i -> new MetricSeries.Series(String.format("h%03d", i), values[i])).toList(), truncated), server.project);
        return server.takeQueued();
    }

    @Test
    void aTruncatedScanSilencesNothing() throws Exception {
        String unread = "radius.freshness{site=zzz}";
        db.transaction(tx -> parts.get(NotificationRuleFiringRepository.class).insert(tx, rule.id(), unread, Instant.now()));
        set("silent_since", SILENT);
        assertEquals(List.of(), scan(900, new double[] {1}, true));
        assertEquals(1, scan(900, new double[] {1}, false).size());
    }

    @Test
    void alertsAndRecoveriesAreCapped() throws Exception {
        int cap = MetricSeries.MAX_NOTIFIED;
        double[] values = new double[2 * cap + 7];
        for (int i = 0; i < cap + 7; i++) {
            values[i] = i + 2;
        }
        List<NotificationMessage> alerts = scan(1, values, false);
        assertEquals(cap + 1, alerts.size());
        assertTrue(alerts.getFirst().subject().contains("{site=h056}"));
        assertTrue(alerts.getLast().subject().contains("7 more series"));
        assertEquals(List.of(), scan(1, values, false));
        for (int i = cap + 7; i < values.length; i++) {
            values[i] = 1000;
        }
        assertEquals(cap, scan(1, values, false).size());
        List<NotificationMessage> recovered = scan(1, new double[values.length], false);
        assertEquals(cap + 1, recovered.size());
        assertTrue(recovered.getLast().subject().contains("no series breaches the threshold"));
        for (int i = 0; i < 7; i++) {
            String summarized = "site=h00" + i + "}";
            assertFalse(recovered.stream().anyMatch(m -> m.subject().contains(summarized)));
        }
        assertEquals(cap, scan(1, new double[values.length], false).size());
        assertEquals(List.of(), scan(1, new double[values.length], false));
    }

    @Test
    void groupsByTagsForEveryAggregation() throws Exception {
        insert(22166, "{\"site\":\"RUINS\",\"nas\":\"10.0.0.1\"}", 1);
        insert(10, "{\"site\":\"RUINS\",\"nas\":\"10.0.0.2\"}", 2);
        insert(30, "{\"site\":\"HILL\",\"nas\":\"10.0.0.3\"}", 1);
        insert(950, "{\"nas\":\"10.0.0.4\"}", 1);
        for (String aggregation : List.of("max", "last", "p95")) {
            List<NotificationMessage> out = evaluate(rule(aggregation, "[\"site\"]"));
            assertEquals(2, out.size());
            assertTrue(out.getFirst().subject().contains(RUINS) && out.get(1).subject().contains("radius.freshness{site=(empty)}"));
        }
        assertTrue(evaluate(rule("max", "[\"site\",\"nas\"]")).getFirst().subject().contains("{site=RUINS, nas=10.0.0.1}"));

        NotificationRule ungrouped = rule("max", "[]");
        EvalResult result = server.evaluate(ungrouped, server.project);
        assertTrue(result.messages().getFirst().subject().contains("Metric radius.freshness is 22166.00"));
        assertFalse(MetricSeries.isPerSeries(ungrouped.ruleType(), ungrouped.config()));
        assertTrue(MetricSeries.isPerSeries(rule.ruleType(), rule.config()));
    }

    @Test
    void anAlertIsRetriedAfterAFailedTransaction() throws Exception {
        report("RUINS", 22166, 2);
        db.transaction(tx -> tx.execute("ALTER TABLE notification_rule_firing RENAME TO moved"));
        assertThrows(Exception.class, this::evaluate);
        db.transaction(tx -> tx.execute("ALTER TABLE moved RENAME TO notification_rule_firing"));
        assertEquals(1, evaluate().size());
    }

    @Test
    void aRecoveryResolvesThePageTheAlertOpened() throws Exception {
        db.transaction(tx -> tx.execute("INSERT INTO escalation_policies (organization_id, name, definition, created_at, updated_at)"
                + " VALUES (?, 'p', '{\"schemaVersion\":1,\"steps\":[]}', ?, ?)", server.organization, Instant.now(), Instant.now()));
        channel = server.channel("escalation", "{\"policyId\":1}");
        rule = rule("last", "[\"site\"]");
        report("RUINS", 22166, 2);
        evaluate();
        assertEquals(List.of(rule.id() + "|" + RUINS + " open"), pages());
        report("RUINS", 100, 1);
        evaluate();
        assertEquals(List.of(rule.id() + "|" + RUINS + " resolved"), pages());
    }

    private List<String> pages() {
        return db.transaction(tx -> tx.createQuery("SELECT dedup_key || ' ' || status FROM pages").mapTo(String.class).list());
    }

    @Test
    void anEditedRuleSendsNothing() throws Exception {
        report("RUINS", 22166, 2);
        db.transaction(tx -> {
            parts.get(NotificationRuleRepository.class).updateEnabled(tx, rule.id(), false);
            return null;
        });
        assertEquals(List.of(), evaluate());
        assertNull(firing(RUINS));
    }
}
