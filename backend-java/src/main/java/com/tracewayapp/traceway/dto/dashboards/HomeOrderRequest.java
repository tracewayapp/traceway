package com.tracewayapp.traceway.dto.dashboards;

import jakarta.validation.constraints.NotEmpty;
import java.util.List;

/** The starred widgets of a project in the order of its home page, each exactly once. */
public record HomeOrderRequest(@NotEmpty List<Integer> ids) {}
