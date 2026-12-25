package com.tracewayapp.traceway.dto.dashboards;

import jakarta.validation.constraints.NotEmpty;
import java.util.List;

/** The widgets of a dashboard in the order it shows them, each exactly once. */
public record WidgetOrderRequest(@NotEmpty List<String> widgetIds) {}
