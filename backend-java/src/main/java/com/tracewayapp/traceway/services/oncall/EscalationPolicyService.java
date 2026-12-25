package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.dto.oncall.EscalationPolicyRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationChannel;
import com.tracewayapp.traceway.models.oncall.EscalationPolicy;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.EscalationPolicyRepository;
import com.tracewayapp.traceway.repositories.transactional.NotificationChannelRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What admins do with the escalation policies of an organization; the {@link Escalator} follows them. */
@Service
public class EscalationPolicyService {
    private final EscalationPolicyRepository escalationPolicyRepository;
    private final ProjectRepository projectRepository;
    private final NotificationChannelRepository notificationChannelRepository;
    private final Definitions definitions;

    EscalationPolicyService(EscalationPolicyRepository escalationPolicyRepository, ProjectRepository projectRepository,
            NotificationChannelRepository notificationChannelRepository, Definitions definitions) {
        this.escalationPolicyRepository = escalationPolicyRepository;
        this.projectRepository = projectRepository;
        this.notificationChannelRepository = notificationChannelRepository;
        this.definitions = definitions;
    }

    public List<EscalationPolicy> list(int organizationId) {
        return escalationPolicyRepository.findByOrganization(organizationId);
    }

    /** The policies of the project's organization. */
    public List<EscalationPolicy> listForProject(UUID projectId) {
        return projectRepository.findById(projectId).map(Project::organizationId).map(this::list).orElse(List.of());
    }

    @Transactional
    public EscalationPolicy create(int organizationId, int userId, EscalationPolicyRequest request) {
        EscalationPolicy policy = EscalationPolicy.created(organizationId, request.name(),
                definition(organizationId, 0, request), userId);
        return policy.withId(escalationPolicyRepository.create(policy));
    }

    /** @param body read once the policy is found */
    @Transactional
    public EscalationPolicy update(int organizationId, int id, Supplier<EscalationPolicyRequest> body) {
        EscalationPolicy policy = get(organizationId, id);
        EscalationPolicyRequest request = body.get();
        EscalationPolicy edited = policy.edited(request.name(), definition(organizationId, id, request));
        escalationPolicyRepository.update(edited);
        return edited;
    }

    /** Refused while an escalation channel uses the policy, so that a rule cannot silently stop paging. */
    @Transactional
    public void delete(int organizationId, int id) {
        get(organizationId, id);
        List<String> channels = notificationChannelRepository.findEscalationByOrganization(organizationId).stream()
                .filter(channel -> Pager.policyId(channel.config()) == id).map(NotificationChannel::name).toList();
        if (!channels.isEmpty()) {
            throw ApiException.invalid("This policy is used by notification channel(s): " + String.join(", ", channels)
                    + ". Remove those channels first.");
        }
        escalationPolicyRepository.delete(id);
    }

    private EscalationPolicy get(int organizationId, int id) {
        return escalationPolicyRepository.findById(id).filter(policy -> policy.organizationId() == organizationId)
                .orElseThrow(() -> ApiException.notFound("Escalation policy not found"));
    }

    /** The definition to store, once name and definition are found usable. */
    private RawJson definition(int organizationId, int policyId, EscalationPolicyRequest request) {
        if (escalationPolicyRepository.findByName(organizationId, request.name()).filter(policy -> policy.id() != policyId)
                .isPresent()) {
            throw ApiException.invalid("An escalation policy with this name already exists.");
        }
        try {
            return RawJson.of(definitions.validPolicy(organizationId, request.definition()));
        } catch (InvalidException e) {
            throw ApiException.invalid(e.getMessage());
        }
    }
}
