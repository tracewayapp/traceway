package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;

import java.util.List;

/** exceptions_v2. */
public interface ExceptionRepository {
    static ExceptionRepository get() {
        return Repositories.get(ExceptionRepository.class);
    }

    void insert(List<ExceptionStackTrace> exceptions);
}
