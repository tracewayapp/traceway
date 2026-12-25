package com.tracewayapp.traceway.dto.dashboards;

import java.util.List;

/** Every dashboard of the organizations of a user. */
public record DashboardLibraryResponse(List<LibraryOrganization> organizations) {}
