package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.dto.PageResponse.PageInfo;
import com.tracewayapp.traceway.models.telemetry.AiTraceSummary;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** @param stats all calls of the range added up, null when that failed */
public record AiCallsResponse(@Nullable List<AiTraceResponse> data, @Nullable AiTraceSummary stats, PageInfo pagination) {}
