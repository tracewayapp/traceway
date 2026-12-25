package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.IngestToken;
import com.tracewayapp.traceway.services.sdkconfig.SdkFrameworks;
import com.tracewayapp.traceway.services.sdkconfig.opamp.OpampService;
import com.tracewayapp.traceway.services.sdkconfig.opamp.ServerAnswer;
import com.tracewayapp.traceway.util.GzipReader;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.BodyErrors;
import com.tracewayapp.traceway.web.RequestBody;
import com.tracewayapp.traceway.web.limits.Admission;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.UploadBody;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Polls of SDKs for their configuration: OpAMP over plain HTTP, protobuf both ways. */
@RestController
class OpampController {
    private static final String CONTENT_TYPE = "application/x-protobuf";
    private static final int MAX_BODY_BYTES = 64 << 10;
    private static final Duration BODY_IDLE = Duration.ofSeconds(5);
    private static final Duration BODY_TOTAL = Duration.ofSeconds(15);

    private final OpampService opampService;

    OpampController(OpampService opampService) {
        this.opampService = opampService;
    }

    @PostMapping("/api/otel/v1/opamp")
    @IngestToken
    @Admission(Admission.Queue.REMOTE_CONFIG)
    @MaxBody(MAX_BODY_BYTES)
    ResponseEntity<byte[]> poll(@CurrentProject Project project, ApiRequest request,
            @RequestHeader(name = "OpAMP-Instance-UID", defaultValue = "") String instanceUid) {
        if (!request.header(HttpHeaders.CONTENT_TYPE).split(";", 2)[0].trim().equals(CONTENT_TYPE)) {
            throw new ApiException(415, "OpAMP over HTTP needs Content-Type: application/x-protobuf; WebSocket is not supported");
        }
        if (!SdkFrameworks.supportsRemoteConfig(project.framework())) {
            throw ApiException.forbidden("OpAMP is only available for browser, Flutter, iOS, Android and React Native projects");
        }
        byte[] message;
        try {
            message = read(request);
        } catch (IOException e) {
            return respond(unreadable(e));
        }
        return respond(opampService.answer(project, message, instanceUid));
    }

    /** The message, decompressed. The limit holds for both forms of it. */
    private static byte[] read(ApiRequest request) throws IOException {
        RequestBody body = request.body();
        body.guard(BODY_IDLE, BODY_TOTAL);
        boolean gzipped = request.header(HttpHeaders.CONTENT_ENCODING).equalsIgnoreCase("gzip");
        try (InputStream content = gzipped ? new GzipReader(body.stream()) : body.stream()) {
            return UploadBody.readUpTo(content, MAX_BODY_BYTES);
        }
    }

    private static ServerAnswer unreadable(IOException error) {
        BodyErrors.Rejection rejection = BodyErrors.classify(error);
        if (rejection == null) {
            return ServerAnswer.badRequest("unreadable body");
        }
        // OpAMP clients must not send a message again that is too large.
        throw rejection.status() == 413 ? ApiException.empty(413) : new ApiException(rejection.status(), rejection.message());
    }

    private static ResponseEntity<byte[]> respond(ServerAnswer answer) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(answer.status())
                .header(HttpHeaders.CONTENT_TYPE, CONTENT_TYPE);
        if (answer.retryAfter() != null) {
            response.header(HttpHeaders.RETRY_AFTER, Long.toString(answer.retryAfter().toSeconds()));
        }
        return response.body(answer.encode());
    }
}
