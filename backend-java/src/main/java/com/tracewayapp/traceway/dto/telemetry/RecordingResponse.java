package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import java.time.OffsetDateTime;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A session replay as the player reads it.
 *
 * @param truncated the recording stops early, because it holds more than one read returns
 */
public record RecordingResponse(@Nullable List<RawJson> events, @OmitEmpty @Nullable List<RawJson> logs,
        @OmitEmpty @Nullable List<RawJson> actions, @OmitEmpty @Nullable OffsetDateTime startedAt,
        @OmitEmpty @Nullable OffsetDateTime endedAt, @OmitEmpty boolean truncated) {}
