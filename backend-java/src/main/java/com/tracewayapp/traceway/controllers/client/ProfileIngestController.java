package com.tracewayapp.traceway.controllers.client;

import com.tracewayapp.traceway.dto.ingest.UploadResponse;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.IngestToken;
import com.tracewayapp.traceway.services.profiling.ProfileIngestService;
import com.tracewayapp.traceway.web.limits.Admission;
import com.tracewayapp.traceway.web.limits.Admission.Prefetch;
import com.tracewayapp.traceway.web.limits.Admission.Queue;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.UploadBody;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Profiles as pprof files. Those of OpenTelemetry come in over OTLP. */
@RestController
class ProfileIngestController {
    private final ProfileIngestService profileIngestService;

    ProfileIngestController(ProfileIngestService profileIngestService) {
        this.profileIngestService = profileIngestService;
    }

    @PostMapping("/api/profiles/ingest")
    @IngestToken
    @MaxBody(MaxBody.OWN)
    @Admission(value = Queue.TELEMETRY, prefetch = Prefetch.REPORT)
    UploadResponse upload(@CurrentProject Project project, UploadBody body, @RequestParam(defaultValue = "") String service,
            @RequestParam(defaultValue = "") String serverName, @RequestParam(defaultValue = "") String appVersion) {
        profileIngestService.storePprof(project, body.bytes("failed to read request body"), service, serverName, appVersion);
        return UploadResponse.STORED;
    }
}
