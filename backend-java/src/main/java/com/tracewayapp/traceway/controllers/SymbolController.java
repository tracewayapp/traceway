package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.symbols.SymbolDetails;
import com.tracewayapp.traceway.dto.symbols.UploadedResponse;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.UploadToken;
import com.tracewayapp.traceway.services.symbolication.upload.SymbolUploadService;
import com.tracewayapp.traceway.web.limits.Admission;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.multipart.MultipartForm;
import com.tracewayapp.traceway.web.multipart.UploadForm;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Symbols of mobile apps, which a build uploads. */
@RestController
class SymbolController {
    private final SymbolUploadService symbolUploadService;

    SymbolController(SymbolUploadService symbolUploadService) {
        this.symbolUploadService = symbolUploadService;
    }

    @PostMapping("/api/symbols/upload")
    @UploadToken
    @MaxBody(MaxBody.OWN)
    @Admission(Admission.Queue.SYMBOLS)
    UploadedResponse upload(@CurrentProject UUID projectId, UploadForm upload) {
        try (MultipartForm form = upload.read()) {
            SymbolDetails details = new SymbolDetails(form.value("proguard_uuid"), form.value("arch"), form.value("debug_id"));
            return new UploadedResponse(symbolUploadService.store(projectId, details, form.files("files")));
        }
    }
}
