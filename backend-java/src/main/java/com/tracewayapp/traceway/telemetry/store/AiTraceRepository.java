package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.AiTrace;

import java.util.List;

/** ai_traces_v2. */
public interface AiTraceRepository {
    static AiTraceRepository get() {
        return Repositories.get(AiTraceRepository.class);
    }

    void insert(List<AiTrace> traces);
}
