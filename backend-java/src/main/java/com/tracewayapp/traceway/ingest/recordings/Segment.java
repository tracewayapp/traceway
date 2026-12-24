package com.tracewayapp.traceway.ingest.recordings;

import com.tracewayapp.traceway.http.binding.GoType;
import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.json.RawJson;

import java.time.OffsetDateTime;

/** One piece of a session replay as an SDK uploads it. The dashboard's player reads the contents; ingest only stores them. */
@GoType("clientmodels.ClientSessionRecording")
public record Segment(String exceptionId, String sessionId, @IntSize(IntSize.Type.INT32) @GoType("int32") int segmentIndex,
        RawJson events, RawJson logs, RawJson actions, OffsetDateTime startedAt, OffsetDateTime endedAt) {
    public Segment {
        exceptionId = exceptionId == null ? "" : exceptionId;
        sessionId = sessionId == null ? "" : sessionId;
    }

    Segment withContents(RawJson newEvents, RawJson newLogs, RawJson newActions) {
        return new Segment(exceptionId, sessionId, segmentIndex, newEvents, newLogs, newActions, startedAt, endedAt);
    }
}
