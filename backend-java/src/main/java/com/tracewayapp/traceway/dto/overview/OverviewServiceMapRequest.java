package com.tracewayapp.traceway.dto.overview;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.dto.telemetry.Period;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Asks which services of the projects called which, of all projects when none is named. */
public record OverviewServiceMapRequest(@Nullable List<UUID> projectIds, @JsonUnwrapped Period period) {}
