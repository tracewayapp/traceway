package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.dto.PageResponse.PageInfo;
import com.tracewayapp.traceway.models.telemetry.EndpointSummary;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** @param stats all requests of the range added up, null when that failed */
public record EndpointRequestsResponse(@Nullable List<EndpointResponse> data, @Nullable EndpointSummary stats,
        PageInfo pagination) {}
