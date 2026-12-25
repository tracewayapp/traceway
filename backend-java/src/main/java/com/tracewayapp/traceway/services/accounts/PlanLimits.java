package com.tracewayapp.traceway.services.accounts;

/**
 * What the plan of a customer includes; everything, unless an application that sells plans brings a bean of its own. It is asked
 * in the transaction that creates one more, so what it counts cannot be outdated, and refuses with
 * {@link com.tracewayapp.traceway.error.ApiException#invalid} and a message for the person.
 */
public interface PlanLimits {
    default void checkProjects(int organizationId) {}

    /** Pending invitations count as members only when the limit counts them. */
    default void checkMembers(int organizationId) {}

    default void checkMonitors(int organizationId) {}

    /** May this user create another organization? A server that is not a cloud server allows only one in all. */
    default void checkOrganizations(int userId) {}
}
