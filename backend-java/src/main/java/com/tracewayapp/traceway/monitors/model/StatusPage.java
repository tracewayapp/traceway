package com.tracewayapp.traceway.monitors.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.json.RawJson;

import java.time.Instant;

/** A public uptime page of an organization. */
public record StatusPage(int id, int organizationId, String slug, String name, @JsonProperty("isPublic") boolean isPublic,
                         RawJson checkIds, String description, String logoKey, String customDomain, Instant createdAt,
                         Instant updatedAt) {
    public StatusPage withId(int newId) {
        return new StatusPage(newId, organizationId, slug, name, isPublic, checkIds, description, logoKey, customDomain, createdAt, updatedAt);
    }

    public StatusPage withLogo(String key, Instant at) {
        return new StatusPage(id, organizationId, slug, name, isPublic, checkIds, description, key, customDomain, createdAt, at);
    }
}
