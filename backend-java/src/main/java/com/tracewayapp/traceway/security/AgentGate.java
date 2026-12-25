package com.tracewayapp.traceway.security;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.AgentWriteEvent;
import com.tracewayapp.traceway.repositories.transactional.AgentWriteEventRepository;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.util.TextFormat;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.RoutePattern;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * An agent credential reaches only endpoints with {@link AgentAccess}. A write also needs the write scope and the consent of the
 * organization, and is recorded in {@code agent_write_events}.
 */
@Component
public class AgentGate {
    static final String FORBIDDEN = "This endpoint is not available to personal access tokens, the CLI, or MCP clients. Use the Traceway dashboard.";
    static final String WRITE_SCOPE = "This credential is read-only. Writes need a write token: create one in the dashboard, or log in with traceway-write.";
    static final String WRITE_DISABLED = "Agent write access is turned off for this organization. An organization admin can turn it on in Settings > Agent Access.";

    private final OrganizationRepository organizationRepository;
    private final AgentWriteEventRepository agentWriteEventRepository;
    private final Db db;

    AgentGate(OrganizationRepository organizationRepository, AgentWriteEventRepository agentWriteEventRepository, Db db) {
        this.organizationRepository = organizationRepository;
        this.agentWriteEventRepository = agentWriteEventRepository;
        this.db = db;
    }

    /** What is recorded once the request is answered. */
    private record Audit(BearerIdentity identity, int organizationId, UUID projectId) {}

    private static final String AUDIT = AgentGate.class.getName() + ".audit";

    /**
     * Lets sessions pass; refuses an agent what is not for agents or not for this one.
     *
     * @param access null for an endpoint that is not for agents
     */
    void authorize(ApiRequest request, @Nullable AgentAccess access) {
        BearerIdentity identity = (BearerIdentity) request.getAttribute(Caller.IDENTITY);
        if (!identity.isAgent()) {
            return;
        }
        if (access == null) {
            throw ApiException.forbidden(FORBIDDEN);
        }
        if (!access.write()) {
            return;
        }
        if (!Scopes.WRITE.equals(identity.scope())) {
            throw ApiException.forbidden(WRITE_SCOPE).with(HttpHeaders.WWW_AUTHENTICATE,
                    "Bearer error=\"insufficient_scope\", scope=\"" + Scopes.WRITE + "\"");
        }
        UUID projectId = Caller.requestedProject(request);
        if (projectId == null) {
            throw ApiException.badRequest("projectId is required");
        }
        OrganizationRepository.AgentWritePolicy policy = db
                .transaction(() -> organizationRepository.agentWritePolicyForProject(projectId, identity.userId()))
                .orElseThrow(() -> ApiException.forbidden("You do not have access to this project"));
        request.setAttribute(AUDIT, new Audit(identity, policy.organizationId(), projectId));
        String organization = RoutePattern.variable(request, "organizationId");
        if (!organization.isEmpty() && !Integer.valueOf(policy.organizationId()).equals(TextFormat.atoi(organization))) {
            throw ApiException.forbidden("projectId must belong to the organization in the request path");
        }
        if (!policy.enabled()) {
            throw ApiException.forbidden(WRITE_DISABLED);
        }
    }

    /** Keeps a record of what an agent changed, or was not allowed to. */
    void answered(ApiRequest request, int status) {
        if (request.getAttribute(AUDIT) instanceof Audit audit) {
            request.removeAttribute(AUDIT);
            save(new AgentWriteEvent(UUID.randomUUID().toString(), audit.organizationId(), audit.projectId().toString(), "",
                    audit.identity().userId(), "", audit.identity().credentialKind(), audit.identity().credentialRef(), "",
                    request.getMethod(), RoutePattern.of(request), request.getServletPath(), status, Instant.now()));
        }
    }

    private void save(AgentWriteEvent event) {
        try {
            db.transaction(() -> {
                agentWriteEventRepository.insert(event);
                return null;
            });
        } catch (RuntimeException e) {
            Log.error("record agent write event (route=" + event.route() + ")", e);
        }
    }
}
