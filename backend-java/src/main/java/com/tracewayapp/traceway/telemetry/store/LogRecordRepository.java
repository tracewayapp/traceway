package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.LogRecord;

import java.util.List;

/** log_records. */
public interface LogRecordRepository {
    void insert(List<LogRecord> records);
}
