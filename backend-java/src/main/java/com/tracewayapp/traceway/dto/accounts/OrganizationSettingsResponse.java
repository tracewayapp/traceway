package com.tracewayapp.traceway.dto.accounts;

import java.util.List;

/**
 * What administrators see of their organization.
 *
 * @param userRole          the role of whoever asks
 * @param agentWriteEnabled whether agents may change anything
 */
public record OrganizationSettingsResponse(OrganizationResponse organization, List<OrganizationMemberResponse> members,
        List<InvitationResponse> invitations, String userRole, boolean agentWriteEnabled) {}
