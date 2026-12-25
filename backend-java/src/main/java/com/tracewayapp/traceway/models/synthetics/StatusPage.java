package com.tracewayapp.traceway.models.synthetics;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;

/** A public uptime page of an organization. */
public record StatusPage(int id, int organizationId, String slug, String name, boolean isPublic, RawJson checkIds,
        String description, String logoKey, String customDomain, Instant createdAt, Instant updatedAt) {
    /** What a slug looks like. */
    public static final String SLUG = "[a-z0-9][a-z0-9-]{1,58}[a-z0-9]";

    public StatusPage withId(int newId) {
        return new StatusPage(newId, organizationId, slug, name, isPublic, checkIds, description, logoKey, customDomain,
                createdAt, updatedAt);
    }

    public StatusPage withLogo(String key, Instant at) {
        return new StatusPage(id, organizationId, slug, name, isPublic, checkIds, description, key, customDomain, createdAt, at);
    }
}
