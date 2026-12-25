package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.dto.projects.ProjectResponse;
import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** @param project the first project, if one was asked for */
public record RegisterResponse(String token, UserResponse user, @OmitEmpty @Nullable ProjectResponse project,
        List<ProjectResponse> projects, List<UserOrganizationResponse> organizations) {}
