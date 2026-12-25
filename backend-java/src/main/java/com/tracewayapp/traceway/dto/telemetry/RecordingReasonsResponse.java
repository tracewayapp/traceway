package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.RecordingReason;
import java.util.List;

/** Why the sessions of a project were recorded, the latest reason first. */
public record RecordingReasonsResponse(List<RecordingReason> reasons) {}
