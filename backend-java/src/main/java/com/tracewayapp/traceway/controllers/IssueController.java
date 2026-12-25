package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.ArchiveRequest;
import com.tracewayapp.traceway.dto.telemetry.ArchiveResponse;
import com.tracewayapp.traceway.dto.telemetry.ExceptionDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.IssueDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.IssueListRequest;
import com.tracewayapp.traceway.dto.telemetry.IssueOccurrencesRequest;
import com.tracewayapp.traceway.dto.telemetry.IssueResponse;
import com.tracewayapp.traceway.dto.telemetry.RecordedAtHint;
import com.tracewayapp.traceway.dto.telemetry.UnarchiveRequest;
import com.tracewayapp.traceway.dto.telemetry.UnarchiveResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.telemetry.IssueService;
import com.tracewayapp.traceway.web.argument.OptionalBody;
import com.tracewayapp.traceway.web.argument.PathId;
import com.tracewayapp.traceway.web.limits.MaxBody;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The issues of a project and their occurrences. */
@RestController
@RequestMapping("/api/exception-stack-traces")
@ProjectAccess
class IssueController {
    private static final long MAX_HASHES_BYTES = 256 << 10;

    private final IssueService issueService;

    IssueController(IssueService issueService) {
        this.issueService = issueService;
    }

    @PostMapping
    @AgentAccess
    PageResponse<IssueResponse> list(@CurrentProject UUID projectId, @Valid @RequestBody IssueListRequest request) {
        return PageResponse.of(issueService.list(projectId, request).map(IssueResponse::of), request.list().pagination());
    }

    @PostMapping("/archive")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    @MaxBody(MAX_HASHES_BYTES)
    ArchiveResponse archive(@CurrentProject UUID projectId, @CurrentUser int userId, @RequestBody ArchiveRequest request) {
        return issueService.archive(projectId, userId, request);
    }

    @PostMapping("/unarchive")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    @MaxBody(MAX_HASHES_BYTES)
    UnarchiveResponse unarchive(@CurrentProject UUID projectId, @RequestBody UnarchiveRequest request) {
        return new UnarchiveResponse(issueService.unarchive(projectId, request));
    }

    @PostMapping("/by-id/{exceptionId}")
    @AgentAccess
    ExceptionDetailResponse getOccurrence(@CurrentProject UUID projectId, @PathId("exception id") UUID exceptionId,
            @OptionalBody RecordedAtHint near) {
        return issueService.getOccurrence(projectId, exceptionId, near.at());
    }

    @PostMapping("/{hash}")
    @AgentAccess
    IssueDetailResponse get(@CurrentProject UUID projectId, @PathVariable String hash,
            @OptionalBody IssueOccurrencesRequest request) {
        return issueService.get(projectId, hash, request.pageOrFirst());
    }
}
