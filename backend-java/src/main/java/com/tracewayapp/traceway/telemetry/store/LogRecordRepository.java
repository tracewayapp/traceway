package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.LogRecord;

import java.util.List;

/** log_records. */
public interface LogRecordRepository {
    static LogRecordRepository get() {
        return Repositories.get(LogRecordRepository.class);
    }

    void insert(List<LogRecord> records);
}
