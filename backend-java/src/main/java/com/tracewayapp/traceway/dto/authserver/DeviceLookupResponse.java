package com.tracewayapp.traceway.dto.authserver;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

/** What the page that approves a login on another device shows about it. */
public record DeviceLookupResponse(@JsonProperty("user_code") String userCode, String status, String clientName, String scope,
        Instant requestedAt, Instant expiresAt, GranteeResponse grantee) {}
