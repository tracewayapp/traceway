package com.tracewayapp.traceway.services.symbolication.upload;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.FileNames;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Keeps the source maps and bundles of a build. */
@Service
public class SourceMapUploadService {
    private static final Set<String> EXTENSIONS = Set.of(".map", ".js", ".cjs", ".mjs");
    private static final long MAX_FILE_BYTES = 50 << 20;

    private final ObjectStore objectStore;
    private final UploadListener uploadListener;

    SourceMapUploadService(ObjectStore objectStore, UploadListener uploadListener) {
        this.objectStore = objectStore;
        this.uploadListener = uploadListener;
    }

    /**
     * Files of other kinds are skipped, so a whole build directory can be sent.
     *
     * @return how many were stored
     */
    public int store(UUID projectId, List<UploadedFile> files) throws IOException {
        if (files.isEmpty()) {
            throw ApiException.badRequest("No files uploaded");
        }
        try (TracedSpan span = Monitoring.startSpan("storing source map upload").set("upload.file_count", files.size())) {
            List<UploadedFile> accepted = files.stream()
                    .filter(file -> EXTENSIONS.contains(FileNames.extension(file.name()))).toList();
            for (UploadedFile file : accepted) {
                if (file.size() > MAX_FILE_BYTES) {
                    throw ApiException.badRequest("File " + file.name() + " exceeds 50MB limit");
                }
            }
            span.set("upload.store_concurrency", SourceMapUpload.CONCURRENCY);
            new SourceMapUpload(uploadListener, projectId, objectStore).store(accepted);
            return accepted.size();
        }
    }
}
