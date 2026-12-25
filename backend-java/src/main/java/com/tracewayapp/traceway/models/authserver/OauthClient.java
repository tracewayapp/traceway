package com.tracewayapp.traceway.models.authserver;

import java.time.Instant;
import java.util.List;

/** A client that registered itself. */
public record OauthClient(String id, String name, List<String> redirectUris, Instant createdAt) {}
