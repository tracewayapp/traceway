package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.ExceptionOwner;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** One occurrence with what it happened in and what led to it. */
public record ExceptionDetailResponse(ExceptionResponse exception, @OmitEmpty @Nullable ExceptionOwner relatedEntity,
        @OmitEmpty @Nullable UUID sessionId, @OmitEmpty @Nullable RecordingResponse sessionRecording) {}
