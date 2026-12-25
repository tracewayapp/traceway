package com.tracewayapp.traceway.controllers.client;

import com.tracewayapp.traceway.dto.ingest.RecordingsRequest;
import com.tracewayapp.traceway.dto.ingest.UploadResponse;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.IngestToken;
import com.tracewayapp.traceway.services.recordings.RecordingIngestService;
import com.tracewayapp.traceway.web.limits.Admission;
import com.tracewayapp.traceway.web.limits.Admission.Prefetch;
import com.tracewayapp.traceway.web.limits.Admission.Queue;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.UploadBody;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Session replays of the SDKs that export everything else over OTLP. */
@RestController
class RecordingController {
    private final RecordingIngestService recordingIngestService;

    RecordingController(RecordingIngestService recordingIngestService) {
        this.recordingIngestService = recordingIngestService;
    }

    @PostMapping("/api/recordings")
    @IngestToken
    @MaxBody(MaxBody.OWN)
    @Admission(value = Queue.TELEMETRY, prefetch = Prefetch.REPORT)
    UploadResponse upload(@CurrentProject Project project, UploadBody body) {
        recordingIngestService.accept(project, body.json(RecordingsRequest.class));
        return UploadResponse.STORED;
    }
}
