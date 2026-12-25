package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.telemetry.GraphStatus;
import com.tracewayapp.traceway.models.telemetry.Span;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One LLM call with the spans below it.
 *
 * @param conversation what was sent and answered, null when it was not stored
 */
public record AiTraceDetailResponse(GraphStatus spanGraphStatus, @OmitEmpty List<Span> spans, AiTraceResponse aiTrace,
        @OmitEmpty @Nullable RawJson conversation) {}
