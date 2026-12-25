package com.tracewayapp.traceway.dto.synthetics;

import java.util.List;

/** The recent incidents of an organization. */
public record IncidentListResponse(List<OrganizationIncidentResponse> incidents) {}
