package com.tracewayapp.traceway.services.setup;

import com.tracewayapp.traceway.dto.setup.CreatedSetupTokenResponse;
import com.tracewayapp.traceway.repositories.transactional.SetupTokenRepository;
import com.tracewayapp.traceway.security.SetupTokens;
import com.tracewayapp.traceway.services.accounts.OrganizationRoles;
import com.tracewayapp.traceway.util.AuthTokens;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The token in the prompt that a member gives to a coding agent. It is good for the setup of one organization. */
@Service
public class SetupTokenService {
    private static final Duration LIFETIME = Duration.ofHours(6);
    private static final int PREFIX_LENGTH = 12;

    private final SetupTokenRepository setupTokenRepository;
    private final OrganizationRoles organizationRoles;

    SetupTokenService(SetupTokenRepository setupTokenRepository, OrganizationRoles organizationRoles) {
        this.setupTokenRepository = setupTokenRepository;
        this.organizationRoles = organizationRoles;
    }

    /** In place of the one the user had for the organization before. */
    @Transactional
    public CreatedSetupTokenResponse create(int organizationId, int userId, String backendUrl) {
        organizationRoles.requireWriter(organizationId, userId);
        String token = AuthTokens.opaque(SetupTokens.PREFIX);
        String prefix = token.substring(0, PREFIX_LENGTH);
        Instant expiresAt = Instant.now().plus(LIFETIME);
        setupTokenRepository.deleteByUserAndOrganization(userId, organizationId);
        setupTokenRepository.create(UUID.randomUUID().toString(), token, prefix, userId, organizationId, expiresAt);
        return new CreatedSetupTokenResponse(token, prefix, expiresAt, organizationId, backendUrl);
    }
}
