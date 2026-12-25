package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.AiTrace;
import java.util.List;

/** ai_traces_v2. */
public interface AiTraceRepository {
    void insert(List<AiTrace> traces);
}
