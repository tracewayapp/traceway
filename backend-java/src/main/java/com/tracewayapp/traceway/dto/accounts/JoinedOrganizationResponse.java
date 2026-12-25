package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.dto.projects.ProjectResponse;
import java.util.List;

/** The organization the account joined, and everything it can see now. */
public record JoinedOrganizationResponse(int organizationId, List<UserOrganizationResponse> organizations,
        List<ProjectResponse> projects) {}
