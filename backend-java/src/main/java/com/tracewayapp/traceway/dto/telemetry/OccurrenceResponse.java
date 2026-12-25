package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.GraphStatus;
import com.tracewayapp.traceway.models.telemetry.Span;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What happened during one request or one run of a task, on its own span and on those below.
 *
 * @param exception the first one thrown
 */
public record OccurrenceResponse(GraphStatus spanGraphStatus, List<Span> spans, boolean hasSpans,
        @OmitEmpty @Nullable ThrownExceptionResponse exception, List<ReportedMessageResponse> messages) {}
