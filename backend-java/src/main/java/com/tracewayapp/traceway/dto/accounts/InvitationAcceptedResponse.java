package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.dto.projects.ProjectResponse;
import java.util.List;

/** Everything the account can see now that it accepted an emailed invitation. */
public record InvitationAcceptedResponse(String message, List<ProjectResponse> projects) {}
