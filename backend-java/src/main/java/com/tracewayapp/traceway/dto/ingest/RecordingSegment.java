package com.tracewayapp.traceway.dto.ingest;

import com.tracewayapp.traceway.json.GoType;
import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.json.RawJson;
import java.time.OffsetDateTime;
import org.jspecify.annotations.Nullable;

/** One piece of a session replay as an SDK uploads it. The dashboard's player reads the contents; ingest only stores them. */
@GoType("clientmodels.ClientSessionRecording")
public record RecordingSegment(String exceptionId, String sessionId,
        @IntSize(IntSize.Type.INT32) @GoType("int32") int segmentIndex, @Nullable RawJson events, @Nullable RawJson logs,
        @Nullable RawJson actions, @Nullable OffsetDateTime startedAt, @Nullable OffsetDateTime endedAt) {
    public RecordingSegment {
        exceptionId = exceptionId == null ? "" : exceptionId;
        sessionId = sessionId == null ? "" : sessionId;
    }

    public RecordingSegment withContents(@Nullable RawJson newEvents, @Nullable RawJson newLogs, @Nullable RawJson newActions) {
        return new RecordingSegment(exceptionId, sessionId, segmentIndex, newEvents, newLogs, newActions, startedAt, endedAt);
    }
}
