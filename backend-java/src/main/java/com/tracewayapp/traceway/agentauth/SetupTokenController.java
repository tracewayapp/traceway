package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.InstanceUrl;
import com.tracewayapp.traceway.projects.ProjectController;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** {@code setup_token.controller.go}: the token in the dashboard's setup prompt, one per user and organization. */
@Singleton
final class SetupTokenController {
    private static final Duration TTL = Duration.ofHours(6);
    private static final int PREFIX_LENGTH = 12;

    private final SetupTokenRepository setupTokenRepository;
    private final ProjectController projectController;
    private final InstanceUrl instanceUrl;

    @Inject
    SetupTokenController(SetupTokenRepository setupTokenRepository, ProjectController projectController,
            InstanceUrl instanceUrl) {
        this.setupTokenRepository = setupTokenRepository;
        this.projectController = projectController;
        this.instanceUrl = instanceUrl;
    }

    record CreateRequest(@Required int organizationId) {}

    /** {@code models.CreateSetupTokenResponse}. */
    record CreateResponse(String token, String prefix, Instant expiresAt, int organizationId, String backendUrl) {}

    void create(Ctx c) {
        CreateRequest req;
        try {
            req = c.bindJson(CreateRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        }
        Handle tx = Db.tx(c);
        if (!projectController.requireOrgWrite(c, tx, req.organizationId())) {
            return;
        }
        int userId = AuthContext.userId(c);
        String token = AuthTokens.opaque(SetupAuth.TOKEN_PREFIX);
        String prefix = token.substring(0, PREFIX_LENGTH);
        Instant expiresAt = Instant.now().plus(TTL);
        SetupTokenRepository tokens = setupTokenRepository;
        tokens.deleteByUserAndOrganization(tx, userId, req.organizationId());
        tokens.create(tx, UUID.randomUUID().toString(), token, prefix, userId, req.organizationId(), expiresAt);
        c.json(201, new CreateResponse(token, prefix, expiresAt, req.organizationId(), instanceUrl.of(c)));
    }
}
