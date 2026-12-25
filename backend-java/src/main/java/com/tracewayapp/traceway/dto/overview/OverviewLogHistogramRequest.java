package com.tracewayapp.traceway.dto.overview;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.dto.telemetry.LogSelection;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Charts how many logs of each level the projects of an organization have, all of them when none is named. */
public record OverviewLogHistogramRequest(@Nullable List<UUID> projectIds, @JsonUnwrapped LogSelection selection, int maxBuckets) {}
