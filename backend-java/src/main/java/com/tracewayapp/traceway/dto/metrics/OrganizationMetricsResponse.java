package com.tracewayapp.traceway.dto.metrics;

import java.util.List;

/**
 * The metrics of the projects of an organization.
 *
 * @param truncated it has more projects than were read
 */
public record OrganizationMetricsResponse(List<OrganizationMetric> metrics, boolean truncated) {}
