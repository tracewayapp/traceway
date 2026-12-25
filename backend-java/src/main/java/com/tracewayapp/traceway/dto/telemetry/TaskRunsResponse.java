package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.dto.PageResponse.PageInfo;
import com.tracewayapp.traceway.models.telemetry.TaskSummary;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** @param stats all runs of the range added up, null when that failed */
public record TaskRunsResponse(@Nullable List<TaskResponse> data, @Nullable TaskSummary stats, PageInfo pagination) {}
