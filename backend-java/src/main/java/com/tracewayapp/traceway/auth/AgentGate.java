package com.tracewayapp.traceway.auth;

import com.tracewayapp.traceway.accounts.AgentWriteEventRepository;
import com.tracewayapp.traceway.accounts.Models.AgentWriteEvent;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.util.GoFormat;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code middleware/agent_gate.go}: an agent credential reaches only allowlisted routes ({@link AgentRoutes}); a
 * write needs the write scope and the organization's opt-in, and is recorded in {@code agent_write_events}.
 */
@Singleton
public final class AgentGate {
    static final String FORBIDDEN = "This endpoint is not available to personal access tokens, the CLI, or MCP clients. Use the Traceway dashboard.";
    static final String WRITE_SCOPE = "This credential is read-only. Writes need a write token: create one in the dashboard, or log in with traceway-write.";
    static final String WRITE_DISABLED = "Agent write access is turned off for this organization. An organization admin can turn it on in Settings > Agent Access.";

    private final OrganizationRepository organizationRepository;
    private final AgentWriteEventRepository agentWriteEventRepository;
    private final Db db;

    @Inject
    AgentGate(OrganizationRepository organizationRepository, AgentWriteEventRepository agentWriteEventRepository, Db db) {
        this.organizationRepository = organizationRepository;
        this.agentWriteEventRepository = agentWriteEventRepository;
        this.db = db;
    }

    void authorize(Ctx c, BearerIdentity identity) throws Exception {
        AgentRoutes.Access access = AgentRoutes.access(c.method(), c.fullPath());
        if (access == null) {
            c.abortWithStatusJson(403, GoJson.error(FORBIDDEN));
            return;
        }
        if (access == AgentRoutes.Access.READ) {
            c.next();
            return;
        }
        if (!Scopes.WRITE.equals(identity.scope())) {
            c.header("WWW-Authenticate", "Bearer error=\"insufficient_scope\", scope=\"" + Scopes.WRITE + "\"");
            c.abortWithStatusJson(403, GoJson.error(WRITE_SCOPE));
            return;
        }
        UUID projectId = AuthContext.extractProjectId(c);
        if (projectId == null) {
            c.abortWithStatusJson(400, GoJson.error("projectId is required"));
            return;
        }
        Optional<OrganizationRepository.AgentWritePolicy> policy;
        try {
            policy = db.transaction(tx -> organizationRepository.agentWritePolicyForProject(tx, projectId, identity.userId()));
        } catch (RuntimeException e) {
            c.abortWithError(500, new IllegalStateException("resolve agent write policy: " + e.getMessage(), e));
            return;
        }
        if (policy.isEmpty()) {
            c.abortWithStatusJson(403, GoJson.error("You do not have access to this project"));
            return;
        }
        int organizationId = policy.get().organizationId();
        String org = c.param("organizationId");
        if (!org.isEmpty()) {
            Integer pathOrg = GoFormat.atoi(org);
            if (pathOrg == null || pathOrg != organizationId) {
                c.abortWithStatusJson(403, GoJson.error("projectId must belong to the organization in the request path"));
                record(c, identity, organizationId, projectId);
                return;
            }
        }
        if (!policy.get().enabled()) {
            c.abortWithStatusJson(403, GoJson.error(WRITE_DISABLED));
            record(c, identity, organizationId, projectId);
            return;
        }
        c.next();
        record(c, identity, organizationId, projectId);
    }

    private void record(Ctx c, BearerIdentity identity, int organizationId, UUID projectId) {
        AgentWriteEvent event = new AgentWriteEvent(UUID.randomUUID().toString(), organizationId, projectId.toString(), "",
                identity.userId(), "", identity.credentialKind(), identity.credentialRef(), "", c.method(), c.fullPath(),
                c.path(), c.responseStatus(), Instant.now());
        try {
            db.transaction(tx -> {
                agentWriteEventRepository.insert(tx, event);
                return null;
            });
        } catch (RuntimeException e) {
            Log.error("record agent write event (route=" + event.route() + ")", e);
        }
    }
}
