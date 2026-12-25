package com.tracewayapp.traceway.dto.accounts;

import java.util.List;

/** What an account without an organization can do: make one, if the server allows another, or join one. */
public record MyInvitationsResponse(boolean canCreateOrganization, List<PendingInvitationResponse> invitations) {}
