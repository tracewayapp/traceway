package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import org.springframework.stereotype.Service;

/** What a user may do in an organization that the body of a request names. One in the path is checked before the handler runs. */
@Service
public class OrganizationRoles {
    public static final String OWNER = "owner";
    public static final String ADMIN = "admin";
    public static final String READ_ONLY = "readonly";

    private final OrganizationRepository organizationRepository;

    OrganizationRoles(OrganizationRepository organizationRepository) {
        this.organizationRepository = organizationRepository;
    }

    /** Refuses who is not a member, or may only read. */
    public void requireWriter(int organizationId, int userId) {
        String role = organizationRepository.getUserRole(organizationId, userId);
        if (role.isEmpty()) {
            throw ApiException.notFound("Organization not found");
        }
        if (role.equals(READ_ONLY)) {
            throw ApiException.forbidden("You have read-only access to this organization");
        }
    }
}
