package com.tracewayapp.traceway.services.authserver;

import com.tracewayapp.traceway.dto.authserver.GranteeResponse;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Tells the consent pages whose access somebody is about to give away. */
@Component
class Grantees {
    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;

    Grantees(UserRepository userRepository, OrganizationRepository organizationRepository) {
        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
    }

    @Transactional
    public GranteeResponse find(int userId) {
        User user = userRepository.findById(userId).orElseThrow(() -> new IllegalStateException("user " + userId + " not found"));
        return new GranteeResponse(user.name(), user.email(), organizationRepository.findAgentGrantOrganizations(userId));
    }
}
