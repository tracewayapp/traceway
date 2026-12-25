package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.StatusPage;
import java.util.List;

/** The status pages of an organization. */
public record StatusPageListResponse(List<StatusPageResponse> statusPages) {
    public static StatusPageListResponse of(List<StatusPage> pages) {
        return new StatusPageListResponse(pages.stream().map(StatusPageResponse::of).toList());
    }
}
