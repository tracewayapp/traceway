package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.notifications.NotificationHistoryEntry;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.repositories.telemetry.FiredNotificationRepository;
import com.tracewayapp.traceway.services.notifications.CheckAlerts.Transition;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The alerts and pages of a monitor that goes down and comes back. */
@ExtendWith(ClosesDatabases.class)
class CheckAlertsTest {
    private static final String DOWN = "[HS API] Check \"api health\" is down";
    private static final String UP = "[HS API] Check \"api health\" recovered";

    private TestServer server;
    private Parts parts;
    private Db db;

    @BeforeEach
    void start(@TempDir Path dir) throws Exception {
        server = new TestServer(dir, Map.of());
        parts = server.parts;
        db = server.db;
    }

    private int slackRule() {
        return server.rule(server.channel("slack", "{\"webhookUrl\":\"https://hooks.example/x\"}"), "check_down", 15, "{}").id();
    }

    private int pagingRule(int policy) {
        return server.rule(server.channel("escalation", "{\"policyId\":" + policy + "}"), "check_down", 15, "{}").id();
    }

    private void policy() {
        db.transaction(() -> db.main().jdbc().sql("INSERT INTO escalation_policies (organization_id, name, definition, created_at, updated_at)"
                + " VALUES (?, 'p', ?, ?, ?)").params(server.organization, "{\"schemaVersion\":1,\"steps\":[{\"targets\":[{\"type\":\"user\",\"id\":"
                + server.alice + "}],\"delayMinutes\":5}],\"repeatCount\":0}", Instant.now(), Instant.now()).update());
    }

    private void went(int id, String name, String to) throws Exception {
        db.<Runnable, Exception>transaction(() -> parts.get(CheckAlerts.class).persistStateChange(new Transition(id, server.project, name, 1, to, "connection refused"))).run();
    }

    private void went(String to) throws Exception {
        went(7, "api health", to);
    }

    private void snooze(int rule, Instant until) {
        db.transaction(() -> db.main().jdbc().sql("UPDATE notification_rules SET snoozed_until = ? WHERE id = ?").params(until, rule).update());
    }

    private List<String> queued() throws Exception {
        return server.takeQueued().stream().map(NotificationMessage::subject).toList();
    }

    private List<String> pages() {
        return db.transaction(() -> db.main().jdbc().sql("SELECT dedup_key || ' ' || status || ' ' || event_count FROM pages ORDER BY id")
                .query(String.class).list());
    }

    @Test
    void alertsForEveryOutage() throws Exception {
        slackRule();
        for (String to : List.of("down", "up", "down", "up")) {
            went(to);
        }
        assertEquals(List.of(DOWN, UP, DOWN, UP), queued());
        went(8, "second", "down");
        went("down");
        assertEquals(List.of("[HS API] Check \"second\" is down", DOWN), queued());
    }

    @Test
    void aSnoozeMutesNoticesUntilItEnds() throws Exception {
        int rule = slackRule();
        went("down");
        snooze(rule, Instant.now().plusSeconds(3600));
        went("up");
        went("down");
        went("up");
        snooze(rule, Instant.now().minusSeconds(1));
        went("down");
        assertEquals(List.of(DOWN, DOWN), queued());
    }

    @Test
    void anUnschedulableRuleSilencesNoOther() throws Exception {
        slackRule();
        int broken = pagingRule(99);
        went("down");
        assertEquals(List.of(DOWN), queued());
        List<NotificationHistoryEntry> history =
                parts.get(FiredNotificationRepository.class).findByProject(server.project, 1, 10, "", null, null).items();
        assertEquals(1, history.size());
        assertEquals(broken, history.getFirst().ruleId());
        assertEquals("failed", history.getFirst().status());
        assertTrue(history.getFirst().errorMessage().contains("policy 99"), history.getFirst().errorMessage());
    }

    @Test
    void pagesOncePerOutageAndResolvesEvenWhileSnoozed() throws Exception {
        policy();
        int rule = pagingRule(1);
        went("up");
        assertEquals(List.of(), pages());
        went("down");
        String key = rule + "|check:7";
        assertEquals(List.of(key + " open 1"), pages());
        snooze(rule, Instant.now().plusSeconds(3600));
        went("up");
        assertEquals(List.of(key + " resolved 1"), pages());
        snooze(rule, null);
        went("down");
        assertEquals(List.of(key + " resolved 1", key + " open 1"), pages());
    }

    @Test
    void aRecoveryThatCannotResolveItsPageFailsTheRun() throws Exception {
        policy();
        pagingRule(1);
        went("down");
        db.transaction(() -> db.main().jdbc().sql("CREATE TRIGGER stuck BEFORE UPDATE ON pages BEGIN SELECT RAISE(ABORT, 'stuck'); END").update());
        assertThrows(Exception.class, () -> went("up"));
        assertTrue(pages().getFirst().contains(" open "));
    }
}
