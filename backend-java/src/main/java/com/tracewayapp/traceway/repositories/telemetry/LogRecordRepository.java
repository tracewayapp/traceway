package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.LogRecord;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** log_records. */
public interface LogRecordRepository {
    void insert(List<LogRecord> records);

    /** Rows to fill for the project; null when the store takes them only as {@link LogRecord}s. */
    default @Nullable LogRows newRows(UUID projectId) {
        return null;
    }
}
