package com.tracewayapp.traceway.dto.sdkconfig;

import com.tracewayapp.traceway.models.sdkconfig.SdkCapture;
import java.time.Instant;
import java.util.List;

/** The captures of a project, the active ones first, and how often clients ask for them. */
public record SdkCaptureListResponse(List<SdkCaptureResponse> data, long heartbeatIntervalSeconds) {
    public static SdkCaptureListResponse of(List<SdkCapture> captures, long heartbeatSeconds) {
        Instant now = Instant.now();
        return new SdkCaptureListResponse(captures.stream().map(capture -> SdkCaptureResponse.of(capture, now)).toList(),
                heartbeatSeconds);
    }
}
