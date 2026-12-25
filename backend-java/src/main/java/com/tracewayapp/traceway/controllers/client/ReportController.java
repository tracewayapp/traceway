package com.tracewayapp.traceway.controllers.client;

import com.tracewayapp.traceway.dto.ingest.ReportRequest;
import com.tracewayapp.traceway.dto.ingest.UploadResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.BodyJson;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.IngestToken;
import com.tracewayapp.traceway.services.ingest.report.ReportIngestService;
import com.tracewayapp.traceway.web.argument.ClientAddress;
import com.tracewayapp.traceway.web.limits.Admission;
import com.tracewayapp.traceway.web.limits.Admission.Prefetch;
import com.tracewayapp.traceway.web.limits.Admission.Queue;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.UploadBody;
import java.io.IOException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** The deprecated native protocol, which browser and mobile SDKs before 2.0 still speak. */
@RestController
class ReportController {
    private static final String DISCARDED = "X-Traceway-Discarded";
    private static final String DROPPED_LOGS = "X-Traceway-Dropped-Logs";

    private final ReportIngestService reportIngestService;

    ReportController(ReportIngestService reportIngestService) {
        this.reportIngestService = reportIngestService;
    }

    @PostMapping("/api/report")
    @IngestToken
    @MaxBody(MaxBody.OWN)
    @Admission(value = Queue.TELEMETRY, prefetch = Prefetch.REPORT)
    ResponseEntity<UploadResponse> report(@CurrentProject Project project, @ClientAddress String address, UploadBody body) {
        ReportRequest report;
        try {
            report = read(body);
        } catch (IOException | BodyJson.UnreadableBodyException e) {
            if (body.discarded(e, project.id())) {
                return ResponseEntity.ok().header(DISCARDED, UploadResponse.TOO_LARGE.discarded()).body(UploadResponse.TOO_LARGE);
            }
            throw body.refusal(e, e.getMessage());
        }
        if (report.problem() != null) {
            throw ApiException.badRequest(report.problem());
        }
        int droppedLogs = reportIngestService.store(project, address, report, body.size());
        ResponseEntity.BodyBuilder answer = ResponseEntity.ok();
        if (droppedLogs > 0) {
            answer.header(DROPPED_LOGS, Integer.toString(droppedLogs));
        }
        return answer.body(UploadResponse.STORED);
    }

    private static ReportRequest read(UploadBody body) throws IOException, BodyJson.UnreadableBodyException {
        try (TracedSpan _ = Monitoring.startSpan("report.parse_body")) {
            byte[] sent;
            try (TracedSpan _ = Monitoring.startSpan("report.read_body")) {
                sent = body.read();
            }
            try (TracedSpan _ = Monitoring.startSpan("report.decode_json").set("report.body_bytes", sent.length)) {
                return BodyJson.decode(sent, ReportRequest.class);
            }
        }
    }
}
