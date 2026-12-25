package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.GraphStatus;
import com.tracewayapp.traceway.models.telemetry.Span;
import com.tracewayapp.traceway.models.telemetry.TraceProject;
import java.util.List;

/**
 * A whole trace across services.
 *
 * @param projects every project that holds spans of it
 */
public record TraceResponse(GraphStatus spanGraphStatus, List<Span> spans, List<TraceProject> projects) {}
