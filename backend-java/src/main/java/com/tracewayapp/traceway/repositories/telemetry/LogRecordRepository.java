package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.LogRecord;
import java.util.List;

/** log_records. */
public interface LogRecordRepository {
    void insert(List<LogRecord> records);
}
