package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.synthetics.StatusPage;
import java.time.Instant;

/** A status page as its administrators see it. */
public record StatusPageResponse(int id, int organizationId, String slug, String name, boolean isPublic, RawJson checkIds,
        String description, String logoKey, String customDomain, Instant createdAt, Instant updatedAt) {

    public static StatusPageResponse of(StatusPage page) {
        return new StatusPageResponse(page.id(), page.organizationId(), page.slug(), page.name(), page.isPublic(),
                page.checkIds(), page.description(), page.logoKey(), page.customDomain(), page.createdAt(), page.updatedAt());
    }
}
