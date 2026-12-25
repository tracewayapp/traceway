package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.models.synthetics.StatusPage;
import java.util.List;

/** One page of the incidents a status page has shown. */
public record StatusPageIncidentsResponse(List<OrganizationIncidentResponse> data, PageResponse.PageInfo pagination,
        Name statusPage) {
    public record Name(int id, String name) {}

    public static StatusPageIncidentsResponse of(StatusPage statusPage, List<OrganizationIncidentResponse> incidents,
            PageRequest page, int total) {
        return new StatusPageIncidentsResponse(incidents, PageResponse.of(incidents, page, total).pagination(),
                new Name(statusPage.id(), statusPage.name()));
    }
}
