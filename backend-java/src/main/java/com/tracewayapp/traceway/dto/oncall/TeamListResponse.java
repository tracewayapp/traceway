package com.tracewayapp.traceway.dto.oncall;

import java.util.List;

/** The teams of an organization, by name. */
public record TeamListResponse(List<TeamDetailResponse> teams) {}
