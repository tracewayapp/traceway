package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.symbols.UploadedResponse;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.UploadToken;
import com.tracewayapp.traceway.services.symbolication.upload.SourceMapUploadService;
import com.tracewayapp.traceway.web.limits.Admission;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.multipart.MultipartForm;
import com.tracewayapp.traceway.web.multipart.UploadForm;
import java.io.IOException;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Source maps and bundles, which a build uploads. */
@RestController
class SourceMapController {
    private final SourceMapUploadService sourceMapUploadService;

    SourceMapController(SourceMapUploadService sourceMapUploadService) {
        this.sourceMapUploadService = sourceMapUploadService;
    }

    @PostMapping("/api/sourcemaps/upload")
    @UploadToken
    @MaxBody(MaxBody.OWN)
    @Admission(Admission.Queue.SYMBOLS)
    UploadedResponse upload(@CurrentProject UUID projectId, UploadForm upload) throws IOException {
        try (MultipartForm form = read(upload)) {
            return new UploadedResponse(sourceMapUploadService.store(projectId, form.files("files")));
        }
    }

    private static MultipartForm read(UploadForm upload) {
        try (TracedSpan _ = Monitoring.startSpan("reading source map upload")) {
            return upload.read();
        }
    }
}
