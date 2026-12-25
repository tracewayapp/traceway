package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.dto.notifications.NotificationChannelRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationChannel;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.EscalationPolicyRepository;
import com.tracewayapp.traceway.repositories.transactional.NotificationChannelRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.services.oncall.Pager;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What members do with the notification channels of a project. */
@Service
public class NotificationChannelService {
    private static final String NO_POLICY = "An escalation policy is required.";

    private final NotificationChannelRepository notificationChannelRepository;
    private final ProjectRepository projectRepository;
    private final EscalationPolicyRepository escalationPolicyRepository;
    private final Adapters adapters;
    private final Pager pager;

    NotificationChannelService(NotificationChannelRepository notificationChannelRepository, ProjectRepository projectRepository,
            EscalationPolicyRepository escalationPolicyRepository, Adapters adapters, Pager pager) {
        this.notificationChannelRepository = notificationChannelRepository;
        this.projectRepository = projectRepository;
        this.escalationPolicyRepository = escalationPolicyRepository;
        this.adapters = adapters;
        this.pager = pager;
    }

    public List<NotificationChannel> list(UUID projectId) {
        return notificationChannelRepository.findByProject(projectId);
    }

    public Optional<NotificationChannel> find(UUID projectId, int id) {
        return notificationChannelRepository.findById(id).filter(channel -> channel.projectId().equals(projectId));
    }

    private NotificationChannel get(UUID projectId, int id) {
        return find(projectId, id).orElseThrow(() -> ApiException.notFound("channel not found"));
    }

    @Transactional
    public NotificationChannel create(UUID projectId, int userId, NotificationChannelRequest request) {
        requireUsable(projectId, request);
        NotificationChannel channel = NotificationChannel.created(projectId, request.name(), request.channelType(),
                request.config(), request.enabled() == null || request.enabled(), userId);
        return channel.withId(notificationChannelRepository.create(channel));
    }

    @Transactional
    public NotificationChannel update(UUID projectId, int id, NotificationChannelRequest request) {
        requireUsable(projectId, request);
        NotificationChannel before = get(projectId, id);
        NotificationChannel edited = before.edited(request.name(), request.channelType(),
                request.config(), request.enabled() == null ? before.enabled() : request.enabled());
        notificationChannelRepository.update(edited);
        return edited;
    }

    /** Does nothing when the project has no such channel. */
    @Transactional
    public void delete(UUID projectId, int id) {
        if (find(projectId, id).isPresent()) {
            notificationChannelRepository.delete(id);
        }
    }

    /**
     * Sends a test message now, outside a transaction because it waits for somebody else's server. An escalation channel
     * opens a real page, so that everything a page goes through is tried.
     */
    public void test(UUID projectId, int id) throws Exception {
        NotificationChannel channel = get(projectId, id);
        if (channel.opensPages()) {
            openTestPage(channel);
            return;
        }
        String problem = adapters.test(channel.channelType(), channel.config(), Messages.testChannel());
        if (problem != null) {
            throw ApiException.invalid(problem);
        }
    }

    private void openTestPage(NotificationChannel channel) throws Exception {
        int policyId = Pager.policyId(channel.config());
        if (policyId == 0) {
            throw ApiException.invalid(NO_POLICY);
        }
        if (!pager.openTestPage(policyId, channel.projectId(), channel.id(), channel.name())) {
            throw ApiException.invalid("A test page for this channel is still open. Resolve it before testing again.");
        }
    }

    private void requireUsable(UUID projectId, NotificationChannelRequest request) {
        if (request.channelType().equals(NotificationChannel.ESCALATION)) {
            requirePolicy(projectId, request.config());
            return;
        }
        String problem = adapters.problem(request.channelType(), request.config());
        if (problem != null) {
            throw ApiException.invalid(problem);
        }
    }

    private void requirePolicy(UUID projectId, RawJson config) {
        int policyId = Pager.policyId(config);
        if (policyId == 0) {
            throw ApiException.invalid(NO_POLICY);
        }
        Integer organizationId = projectRepository.findById(projectId).map(Project::organizationId).orElse(null);
        if (organizationId == null || escalationPolicyRepository.findById(policyId)
                .filter(policy -> policy.organizationId() == organizationId).isEmpty()) {
            throw ApiException.invalid("Escalation policy not found in this project's organization.");
        }
    }
}
