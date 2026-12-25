package com.tracewayapp.traceway.dto.dashboards;

import java.util.List;

/** The dashboards of one organization, and the role the user has in it. */
public record LibraryOrganization(int id, String name, String role, List<LibraryDashboard> dashboards) {}
