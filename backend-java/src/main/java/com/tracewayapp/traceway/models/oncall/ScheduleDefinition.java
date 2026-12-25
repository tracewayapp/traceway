package com.tracewayapp.traceway.models.oncall;

import java.util.List;

/** The JSON of {@code oncall_schedules.definition}. */
public record ScheduleDefinition(int schemaVersion, List<Layer> layers) {}
