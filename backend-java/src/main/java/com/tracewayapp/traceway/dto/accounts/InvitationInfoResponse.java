package com.tracewayapp.traceway.dto.accounts;

/**
 * What the page behind an emailed invitation shows before anybody signs in.
 *
 * @param existsAsUser whether the invited address has an account already
 */
public record InvitationInfoResponse(String email, String organizationName, String inviterName, boolean existsAsUser,
        String role) {}
