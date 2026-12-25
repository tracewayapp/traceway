package com.tracewayapp.traceway.dto.ingest;

import com.tracewayapp.traceway.json.GoType;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Replay segments, some of which may be null, and the source map id of each script their console lines name. */
@GoType("clientcontrollers.RecordingsRequest")
public record RecordingsRequest(@Nullable Map<String, String> debugIds,
        @GoType("[]*clientmodels.ClientSessionRecording") List<RecordingSegment> segments) {
    public RecordingsRequest {
        segments = segments == null ? List.of() : segments;
    }
}
