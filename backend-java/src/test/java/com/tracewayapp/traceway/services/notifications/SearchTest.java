package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.models.notifications.FiredNotification;
import com.tracewayapp.traceway.models.notifications.NotificationHistoryEntry;
import com.tracewayapp.traceway.models.oncall.Page;
import com.tracewayapp.traceway.repositories.telemetry.FiredNotificationRepository;
import com.tracewayapp.traceway.repositories.transactional.PageRepository;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Searches match the text as written, wildcards and escape characters included. */
@ExtendWith(ClosesDatabases.class)
class SearchTest {
    private static final List<String> SUBJECTS = List.of("disk 90% full", "disk 90 full", "rate_limit", "rateXlimit", "stop!",
            "path C:\\temp", "\u00c9CART", "plain");

    @Test
    void wildcardsAreLiteral(@TempDir Path dir) throws Exception {
        TestServer server = new TestServer(dir, Map.of());
        Instant now = Instant.now();
        for (int i = 0; i < SUBJECTS.size(); i++) {
            String subject = SUBJECTS.get(i);
            int n = i;
            server.parts.get(FiredNotificationRepository.class).insert(new FiredNotification(server.project, 1, "new_error", "rule", "slack", "Ops",
                    "info", subject, "", "sent", "", "", "", now.plusSeconds(i)));
            server.db.transaction(() -> server.db.main().jdbc().sql("INSERT INTO pages (organization_id, project_id, policy_snapshot, rule_name, rule_type,"
                    + " subject, body, url, severity, status, dedup_key, last_event_at, created_at, updated_at)"
                    + " VALUES (?, ?, '{}', 'rule', 'new_error', ?, '', '', 'info', 'open', ?, ?, ?, ?)").params(server.organization,
                    server.project, subject, "k" + n, now, now, now).update());
        }
        Map<String, List<String>> found = Map.of("90% F", List.of("disk 90% full"), "_", List.of("rate_limit"), "!", List.of("stop!"),
                "C:\\T", List.of("path C:\\temp"), "%", List.of("disk 90% full"), "!%", List.of(), "RULE", SUBJECTS);
        found.forEach((search, subjects) -> {
            assertEquals(subjects.stream().sorted().toList(), history(server, search), search);
            List<Page> pages = server.db.transaction(() ->
                    server.parts.get(PageRepository.class).findByOrganization(server.organization, "", search, null, null, 50, 0));
            assertEquals(subjects.stream().sorted().toList(), pages.stream().map(Page::subject).sorted().toList(), search);
            assertEquals(subjects.size(), server.db.<Integer, RuntimeException>transaction(() ->
                    server.parts.get(PageRepository.class).countByOrganization(server.organization, "", search, null, null)), search);
        });
        assertEquals(List.of("\u00c9CART"), history(server, "\u00c9cart"));
        assertEquals(SUBJECTS.size(), history(server, "ops").size());
    }

    private static List<String> history(TestServer server, String search) {
        return server.parts.get(FiredNotificationRepository.class).findByProject(server.project, 1, 50, search, null, null).items().stream()
                .map(NotificationHistoryEntry::subject).sorted().toList();
    }
}
