package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.dto.PageResponse.PageInfo;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.telemetry.ExceptionOwner;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * An issue with a page of its occurrences. The rest is about the newest one on that page.
 *
 * @param relatedEntity what it happened in
 * @param sessionId the session it happened in, whose whole recording the page links to
 */
public record IssueDetailResponse(IssueResponse group, @Nullable List<ExceptionResponse> occurrences, PageInfo pagination,
        @OmitEmpty @Nullable RecordingResponse sessionRecording, @OmitEmpty @Nullable ExceptionOwner relatedEntity,
        @OmitEmpty @Nullable UUID sessionId) {}
