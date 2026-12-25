package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.accounts.CreateOrganizationRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.AgentWriteEvent;
import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.models.accounts.UserOrganization;
import com.tracewayapp.traceway.repositories.transactional.AgentWriteEventRepository;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.TextFormat;
import com.tracewayapp.traceway.util.TimeZones;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Organizations and their settings. */
@Service
public class OrganizationService {
    private static final int MAX_NAME_LENGTH = 100;
    private static final String DEFAULT_TIMEZONE = "UTC";

    private final Config config;
    private final OrganizationRepository organizationRepository;
    private final OrganizationCreation organizationCreation;
    private final PlanLimits planLimits;
    private final UserRepository userRepository;
    private final AgentWriteEventRepository agentWriteEventRepository;

    OrganizationService(Config config, OrganizationRepository organizationRepository, OrganizationCreation organizationCreation,
            PlanLimits planLimits, UserRepository userRepository, AgentWriteEventRepository agentWriteEventRepository) {
        this.config = config;
        this.organizationRepository = organizationRepository;
        this.organizationCreation = organizationCreation;
        this.planLimits = planLimits;
        this.userRepository = userRepository;
        this.agentWriteEventRepository = agentWriteEventRepository;
    }

    /** Whether somebody set up this server, which its sign-in page asks. A cloud server does not say. */
    public boolean anyExists() {
        if (config.cloudMode()) {
            throw ApiException.notFound("Not found");
        }
        return organizationRepository.hasOrganizations();
    }

    public Organization get(int id) {
        return organizationRepository.findById(id).orElseThrow(() -> ApiException.notFound("Organization not found"));
    }

    @Transactional
    public UserOrganization create(int userId, CreateOrganizationRequest request) {
        if (request.name().isEmpty()) {
            throw ApiException.badRequest("Organization name is required");
        }
        String name = Strings.trimSpace(request.name());
        if (name.isEmpty() || TextFormat.runeCount(name) > MAX_NAME_LENGTH) {
            throw ApiException.invalid("Organization name must be between 1 and 100 characters");
        }
        String timezone = timezone(request);
        if (!config.cloudMode() && organizationRepository.hasOrganizations()) {
            throw ApiException.invalid("This instance already has an organization. Ask an administrator to invite you to it.");
        }
        planLimits.checkOrganizations(userId);
        User owner = userRepository.findById(userId).orElseThrow();
        Organization organization = organizationCreation.create(name, timezone, owner);
        return new UserOrganization(organization.id(), name, OrganizationRoles.OWNER, timezone);
    }

    private static String timezone(CreateOrganizationRequest request) {
        String timezone = Strings.trimSpace(request.timezone());
        if (timezone.isEmpty()) {
            return DEFAULT_TIMEZONE;
        }
        String problem = TimeZones.timezoneProblem(timezone);
        if (problem != null) {
            throw ApiException.invalid(problem);
        }
        return timezone;
    }

    @Transactional
    public void setTimezone(int id, String timezone) {
        if (TimeZones.loadLocation(timezone) == null) {
            throw ApiException.badRequest("Invalid timezone");
        }
        organizationRepository.updateTimezone(id, timezone);
    }

    public boolean allowsAgentWrites(int id) {
        return organizationRepository.getAgentWriteEnabled(id);
    }

    @Transactional
    public void allowAgentWrites(int id, boolean allowed) {
        organizationRepository.setAgentWriteEnabled(id, allowed);
    }

    public int countAgentWrites(int id) {
        return agentWriteEventRepository.countByOrganization(id);
    }

    public List<AgentWriteEvent> agentWrites(int id, PageRequest page) {
        return agentWriteEventRepository.listByOrganization(id, page.pageSize(), page.offset());
    }
}
