package com.tracewayapp.traceway.dto.setup;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.dto.projects.BatchProjectResponse;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * How the member decided about a plan.
 *
 * @param projects only of an approved plan
 * @param reason   only of a rejected plan
 * @param status   {@code none}, {@code pending}, {@code approved} or {@code rejected}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SetupPlanStatusResponse(@Nullable List<BatchProjectResponse> projects, @Nullable String reason, String status) {}
