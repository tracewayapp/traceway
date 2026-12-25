package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.accounts.User;

/**
 * Hears of every new organization, in the transaction that creates it: by registration, single sign-on, the dashboard or the
 * bootstrap file. A failure undoes the registration.
 */
@FunctionalInterface
public interface RegistrationListener {
    void registered(Organization organization, User owner);
}
