package com.tracewayapp.traceway.dto.overview;

import java.time.Instant;
import java.util.List;

/** The servers of an organization. {@code partial} says that a project could not be read. */
public record OrganizationServersResponse(boolean partial, Instant refreshedAt, List<ServerResponse> servers) {}
