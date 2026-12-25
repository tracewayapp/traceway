package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.dto.projects.ProjectResponse;
import com.tracewayapp.traceway.json.OmitEmpty;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Who signed in, and what they may see.
 *
 * @param token        empty when the caller has one already
 * @param refreshToken only for the CLI, like {@code expiresIn}, the seconds its token lasts
 */
public record LoginResponse(String token, @OmitEmpty String refreshToken, @OmitEmpty int expiresIn, UserResponse user,
        List<ProjectResponse> projects, @Nullable List<UserOrganizationResponse> organizations) {}
