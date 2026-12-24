package com.tracewayapp.traceway.symbolication.upload;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.multipart.MultipartForm;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.GoPath;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** {@code sourcemap.controller.go}. */
@Singleton
public final class SourceMapController {
    private static final Set<String> EXTENSIONS = Set.of(".map", ".js", ".cjs", ".mjs");
    private static final long MAX_FILE_BYTES = 50 << 20;

    private final ObjectStore objectStore;
    private final UploadListener uploadListener;

    @Inject
    SourceMapController(ObjectStore objectStore, UploadListener uploadListener) {
        this.objectStore = objectStore;
        this.uploadListener = uploadListener;
    }

    /** Files of other kinds are skipped, so a whole build directory can be sent. */
    public void upload(Ctx c) {
        try (MultipartForm form = read(c)) {
            if (form == null) {
                return;
            }
            List<MultipartForm.File> files = form.files("files");
            if (files.isEmpty()) {
                c.json(400, GoJson.error("No files uploaded"));
                return;
            }
            store(c, files);
        }
    }

    private static MultipartForm read(Ctx c) {
        try (TracedSpan _ = Monitoring.startSpan("reading source map upload")) {
            return UploadForm.read(c, UploadForm.MAX_BYTES);
        }
    }

    private void store(Ctx c, List<MultipartForm.File> files) {
        try (TracedSpan span = Monitoring.startSpan("storing source map upload").set("upload.file_count", files.size())) {
            List<MultipartForm.File> accepted = files.stream()
                    .filter(file -> EXTENSIONS.contains(GoPath.extension(file.name()))).toList();
            for (MultipartForm.File file : accepted) {
                if (file.size() > MAX_FILE_BYTES) {
                    c.json(400, GoJson.error("File " + file.name() + " exceeds 50MB limit"));
                    return;
                }
            }
            span.set("upload.store_concurrency", SourceMapUpload.CONCURRENCY);
            new SourceMapUpload(uploadListener, AuthContext.projectId(c), objectStore).store(accepted);
            c.json(200, Map.of("uploaded", accepted.size()));
        } catch (IOException e) {
            c.abortWithError(500, e);
        }
    }
}
