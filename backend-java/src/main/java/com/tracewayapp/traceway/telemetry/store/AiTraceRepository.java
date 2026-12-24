package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.AiTrace;

import java.util.List;

/** ai_traces_v2. */
public interface AiTraceRepository {
    void insert(List<AiTrace> traces);
}
