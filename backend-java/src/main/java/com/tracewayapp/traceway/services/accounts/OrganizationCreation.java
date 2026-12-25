package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Makes an organization together with its owner. */
@Service
public class OrganizationCreation {
    private final OrganizationRepository organizationRepository;
    private final List<RegistrationListener> listeners;

    OrganizationCreation(OrganizationRepository organizationRepository, List<RegistrationListener> listeners) {
        this.organizationRepository = organizationRepository;
        this.listeners = listeners;
    }

    @Transactional
    public Organization create(String name, String timezone, User owner) {
        Organization organization = organizationRepository.create(name, timezone);
        organizationRepository.addUser(organization.id(), owner.id(), OrganizationRoles.OWNER);
        announce(organization, owner);
        return organization;
    }

    /** Tells the listeners about an organization that was made otherwise. */
    public void announce(Organization organization, User owner) {
        listeners.forEach(listener -> listener.registered(organization, owner));
    }
}
