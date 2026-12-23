package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.Models.AgentGrantOrganization;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.db.Db;

import java.util.List;

/**
 * {@code models.AgentGrantee}: the account an agent login is approved on and every organization of it, because the
 * login reaches all of them and the consent pages say so.
 */
record Grantee(String name, String email, List<AgentGrantOrganization> organizations) {
    static Grantee of(int userId) {
        return Db.transaction(tx -> {
            User user = UserRepository.get().findById(tx, userId)
                    .orElseThrow(() -> new IllegalStateException("user " + userId + " not found"));
            return new Grantee(user.name(), user.email(), OrganizationRepository.get().findAgentGrantOrganizations(tx, userId));
        });
    }
}
