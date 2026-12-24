package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.oncall.OncallModels.Page;
import com.tracewayapp.traceway.oncall.OncallModels.PageNotification;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import org.jdbi.v3.core.Handle;

/**
 * {@code ack.controller.go}: acknowledging from a delivery's link without signing in. Reading never acknowledges, since
 * mail scanners follow links. A token is good for one page only and stops working once that page is resolved.
 */
@Singleton
final class AckController {
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final PageNotificationRepository pageNotificationRepository;
    private final PageRepository pageRepository;
    private final Pager pager;

    @Inject
    AckController(ProjectRepository projectRepository, UserRepository userRepository,
            PageNotificationRepository pageNotificationRepository, PageRepository pageRepository, Pager pager) {
        this.projectRepository = projectRepository;
        this.userRepository = userRepository;
        this.pageNotificationRepository = pageNotificationRepository;
        this.pageRepository = pageRepository;
        this.pager = pager;
    }

    record View(String subject, String body, String severity, String urgency, String status, String ruleName,
                String projectName, int eventCount, Instant lastEventAt, Instant createdAt, Instant acknowledgedAt,
                @Nullable String acknowledgedByName) {}

    private record Target(Page page, PageNotification delivery) {}

    void get(Ctx c) {
        Target target = load(c);
        if (target == null) {
            return;
        }
        Handle tx = Db.tx(c);
        Page p = target.page;
        String project = projectRepository.findById(tx, p.projectId()).map(Project::name).orElse("");
        String by = p.acknowledgedBy() == null ? null
                : userRepository.findById(tx, p.acknowledgedBy()).map(User::name).orElse(null);
        c.json(200, new View(p.subject(), p.body(), p.severity(), p.urgency(), p.status(), p.ruleName(), project,
                p.eventCount(), p.lastEventAt(), p.createdAt(), p.acknowledgedAt(), by));
    }

    /** Attributed to whom the delivery was sent. A second tap answers like the first. */
    void acknowledge(Ctx c) {
        Target target = load(c);
        if (target == null) {
            return;
        }
        Integer userId = target.delivery.userId();
        if (target.page.status().equals(OncallModels.ACKNOWLEDGED)
                || !pager.acknowledge(Db.tx(c), target.page.id(), userId, "link", Instant.now())) {
            c.json(200, GoJson.h("status", OncallModels.ACKNOWLEDGED));
            return;
        }
        c.json(200, GoJson.h("status", OncallModels.ACKNOWLEDGED, "acknowledgedBy", userId));
    }

    private Target load(Ctx c) {
        String token = c.param("token");
        int length = GoStrings.utf8Length(token);
        if (token.startsWith("twk_") && length >= 40 && length <= 64) {
            Handle tx = Db.tx(c);
            PageNotification delivery = pageNotificationRepository.findByAckTokenHash(tx, AuthTokens.hash(token)).orElse(null);
            Page page = delivery == null ? null : pageRepository.findById(tx, delivery.pageId()).orElse(null);
            if (page != null && !page.status().equals(OncallModels.RESOLVED)) {
                return new Target(page, delivery);
            }
        }
        c.json(404, GoJson.error("Page not found"));
        return null;
    }
}
