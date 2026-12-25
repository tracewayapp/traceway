package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.dto.oncall.PageConflictResponse;
import com.tracewayapp.traceway.dto.oncall.ResolvePagesRequest;
import com.tracewayapp.traceway.dto.oncall.ResolvedPagesResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.models.oncall.EscalationPolicy;
import com.tracewayapp.traceway.models.oncall.Page;
import com.tracewayapp.traceway.repositories.transactional.EscalationPolicyRepository;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.PageRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import com.tracewayapp.traceway.services.projects.ProjectCreation;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ExtendWith(ClosesDatabases.class)
class PageServiceTest {
    private static final String HASH = "0123456789abcdef";

    private TestServer server;
    private PageService pages;
    private int policy;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of());
        pages = server.parts.get(PageService.class);
        policy = server.db.transaction(() -> server.parts.get(EscalationPolicyRepository.class).create(EscalationPolicy.created(
                server.organization, "Default", new RawJson("{\"schemaVersion\":1,\"steps\":[{\"targets\":[{\"type\":\"user\",\"id\":"
                        + server.alice + "}],\"delayMinutes\":5}],\"repeatCount\":0}"), server.alice)));
    }

    /** An open page of a rule. */
    private int open(UUID projectId, String ruleType, String token) throws Exception {
        int ruleId = projectId.hashCode() & 0xffff;
        server.parts.get(Pager.class).openPage(new RawJson("{\"policyId\":" + policy + "}"),
                new NotificationRuleWithChannel(ruleId, projectId, 1, "Rule", ruleType, null, true, 0, "", null, null, null, null,
                        "On call", "escalation"),
                NotificationMessage.of("Something broke", "Really", NotificationMessage.CRITICAL, "", null)
                        .withRule(ruleType, "Rule").withDedupToken(token));
        return server.parts.get(PageRepository.class).findUnresolvedByDedupKey(ruleId + "|" + token).orElseThrow().id();
    }

    private String status(int page) {
        return server.parts.get(PageRepository.class).findById(page).orElseThrow().status();
    }

    private int viewer() {
        return server.db.transaction(() -> {
            int id = server.parts.get(UserRepository.class).create("viewer@example.com", "Viewer", "x").id();
            server.parts.get(OrganizationRepository.class).addUser(server.organization, id, "readonly");
            return id;
        });
    }

    @Test
    void whoMayOnlyReadResolvesAPageButNotWithItsIssue() throws Exception {
        int viewer = viewer();
        int page = open(server.project, "new_error", HASH);
        assertEquals(403, assertThrows(ApiException.class, () -> pages.resolve(server.project, page, viewer, true)).status());
        assertEquals(Page.OPEN, status(page));
        pages.resolve(server.project, page, viewer, false);
        assertEquals(Page.RESOLVED, status(page));
    }

    @Test
    void aPageWithoutAnIssueStaysOpenWhenAnIssueWasToBeArchived() throws Exception {
        int page = open(server.project, "error_rate_threshold", "");
        ApiException refusal = assertThrows(ApiException.class, () -> pages.resolve(server.project, page, server.alice, true));
        assertEquals("This page is not linked to an issue", refusal.getMessage());
        assertEquals(Page.OPEN, status(page));
    }

    @Test
    void aSecondAcknowledgeSaysWhatThePageIs() throws Exception {
        int page = open(server.project, "new_error", HASH);
        pages.acknowledge(server.project, page, server.alice);
        ApiException refusal = assertThrows(ApiException.class, () -> pages.acknowledge(server.project, page, server.bob));
        assertEquals(409, refusal.status());
        assertEquals(new PageConflictResponse("Page is not open", Page.ACKNOWLEDGED), refusal.body());
    }

    @Test
    void aSelectionSkipsPagesOfOtherProjects() throws Exception {
        UUID other = server.db.transaction(() -> server.parts.get(ProjectCreation.class)
                .create("Other", "gin", server.organization, server.alice).id());
        int own = open(server.project, "new_error", HASH);
        int foreign = open(other, "new_error", HASH);
        List<Long> ids = List.of((long) own, (long) own, (long) foreign, 1L << 40);
        assertEquals(1, pages.acknowledgeAll(server.project, server.alice, ids));
        assertEquals(new ResolvedPagesResponse(0, 1), pages.resolveAll(server.project, server.alice, new ResolvePagesRequest(ids, false)));
        assertEquals(Page.OPEN, status(foreign));
    }

    @Test
    void issuesAreArchivedEvenWhenSomebodyElseResolvedTheirPages() throws Exception {
        int page = open(server.project, "new_error", HASH);
        pages.resolve(server.project, page, server.bob, false);
        assertEquals(new ResolvedPagesResponse(1, 0),
                pages.resolveAll(server.project, server.alice, new ResolvePagesRequest(List.of((long) page), true)));
    }
}
