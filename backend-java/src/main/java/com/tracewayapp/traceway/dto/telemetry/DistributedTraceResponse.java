package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.GraphStatus;
import com.tracewayapp.traceway.models.telemetry.Span;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** The requests, task runs and LLM calls of one trace, in every project the user can read. */
public record DistributedTraceResponse(String traceId, List<Node> nodes) {
    /**
     * One of them, or an exception that happened in none.
     *
     * @param parentEntitySpanId the span of the nearest node above, which spans of no node may separate
     */
    public record Node(UUID projectId, String projectName, String traceType, String traceId, String spanId,
            @OmitEmpty @Nullable EndpointResponse endpoint, @OmitEmpty @Nullable TaskResponse task,
            @OmitEmpty @Nullable AiTraceResponse aiTrace, @OmitEmpty @Nullable GraphStatus spanGraphStatus, List<Span> spans,
            @OmitEmpty @Nullable ThrownExceptionResponse exception, @OmitEmpty String parentEntitySpanId) {}
}
