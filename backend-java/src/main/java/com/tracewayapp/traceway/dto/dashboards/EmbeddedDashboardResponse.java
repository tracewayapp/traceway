package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.time.Instant;
import java.util.List;

/**
 * A shared dashboard as the holder of its link sees it.
 *
 * @param widgetToken of a link whose range ends when it is opened: reads the widgets over the range answered here
 */
public record EmbeddedDashboardResponse(Instant expiresAt, long expiresInSeconds, Instant from, String name, Instant to,
        @OmitEmpty String widgetToken, List<WidgetResponse> widgets) {}
