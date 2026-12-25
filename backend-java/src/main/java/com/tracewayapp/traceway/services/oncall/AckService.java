package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.dto.oncall.AckPageResponse;
import com.tracewayapp.traceway.dto.oncall.AcknowledgedResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.models.oncall.Page;
import com.tracewayapp.traceway.models.oncall.PageNotification;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.PageNotificationRepository;
import com.tracewayapp.traceway.repositories.transactional.PageRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.util.AuthTokens;
import com.tracewayapp.traceway.util.Strings;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Acknowledging a page with the token of a message's link. A token is good for that page only, until it is resolved. */
@Service
public class AckService {
    static final String TOKEN_PREFIX = "twk_";
    private static final int MIN_TOKEN_LENGTH = 40;
    private static final int MAX_TOKEN_LENGTH = 64;

    private final PageNotificationRepository pageNotificationRepository;
    private final PageRepository pageRepository;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final Pager pager;

    AckService(PageNotificationRepository pageNotificationRepository, PageRepository pageRepository,
            ProjectRepository projectRepository, UserRepository userRepository, Pager pager) {
        this.pageNotificationRepository = pageNotificationRepository;
        this.pageRepository = pageRepository;
        this.projectRepository = projectRepository;
        this.userRepository = userRepository;
        this.pager = pager;
    }

    /** The message the link was in, and the page it was sent for. */
    private record Target(PageNotification notification, Page page) {}

    public AckPageResponse get(String token) {
        Page page = find(token).page;
        String project = projectRepository.findById(page.projectId()).map(Project::name).orElse("");
        String acknowledgedBy = page.acknowledgedBy() == null ? null
                : userRepository.findById(page.acknowledgedBy()).map(User::name).orElse(null);
        return new AckPageResponse(page.subject(), page.body(), page.severity(), page.urgency(), page.status(), page.ruleName(),
                project, page.eventCount(), page.lastEventAt(), page.createdAt(), page.acknowledgedAt(), acknowledgedBy);
    }

    /** Acknowledges in the name of whom the message was sent to. Doing it again changes nothing. */
    @Transactional
    public AcknowledgedResponse acknowledge(String token) {
        Target target = find(token);
        Integer userId = target.notification.userId();
        boolean acknowledged = !target.page.status().equals(Page.ACKNOWLEDGED)
                && pager.acknowledge(target.page.id(), userId, "link", Instant.now());
        return new AcknowledgedResponse(acknowledged ? userId : null, Page.ACKNOWLEDGED);
    }

    private Target find(String token) {
        int length = Strings.utf8Length(token);
        if (token.startsWith(TOKEN_PREFIX) && length >= MIN_TOKEN_LENGTH && length <= MAX_TOKEN_LENGTH) {
            PageNotification notification = pageNotificationRepository.findByAckTokenHash(AuthTokens.hash(token)).orElse(null);
            Page page = notification == null ? null : pageRepository.findById(notification.pageId()).orElse(null);
            if (page != null && !page.status().equals(Page.RESOLVED)) {
                return new Target(notification, page);
            }
        }
        throw ApiException.notFound("Page not found");
    }
}
