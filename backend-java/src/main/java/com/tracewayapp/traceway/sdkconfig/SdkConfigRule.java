package com.tracewayapp.traceway.sdkconfig;

import com.tracewayapp.traceway.json.RawJson;

import java.time.Instant;
import java.util.UUID;

/** A row of {@code sdk_config_rules}: settings for the clients whose attributes match, applied in position order. */
public record SdkConfigRule(
        long id,
        UUID projectId,
        String name,
        int position,
        boolean enabled,
        RawJson conditions,
        RawJson settings,
        Integer createdBy,
        Instant createdAt,
        Instant updatedAt) {}
