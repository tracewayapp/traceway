package com.tracewayapp.traceway.dto.oncall;

import java.util.List;

/** A schedule and the overrides of its next 30 days. */
public record ScheduleDetailResponse(List<OverrideResponse> overrides, ScheduleResponse schedule) {}
