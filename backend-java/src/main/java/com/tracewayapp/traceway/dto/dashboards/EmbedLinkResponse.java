package com.tracewayapp.traceway.dto.dashboards;

import java.time.Instant;
import java.util.UUID;

/**
 * A share link.
 *
 * @param embedPath the page to open or frame, with the token in its fragment
 */
public record EmbedLinkResponse(UUID dashboardUuid, String embedPath, Instant expiresAt, long expiresInSeconds, String token) {}
