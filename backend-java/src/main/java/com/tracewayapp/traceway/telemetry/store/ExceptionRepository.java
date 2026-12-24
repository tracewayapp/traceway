package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;

import java.util.List;

/** exceptions_v2. */
public interface ExceptionRepository {
    void insert(List<ExceptionStackTrace> exceptions);
}
