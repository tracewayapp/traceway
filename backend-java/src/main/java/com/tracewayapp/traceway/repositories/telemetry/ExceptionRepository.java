package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import java.util.List;

/** exceptions_v2. */
public interface ExceptionRepository {
    void insert(List<ExceptionStackTrace> exceptions);
}
