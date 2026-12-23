package com.tracewayapp.traceway.symbolication.upload;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.multipart.MultipartForm;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.GoPath;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** {@code sourcemap.controller.go}. */
public final class SourceMapController {
    private static final Set<String> EXTENSIONS = Set.of(".map", ".js", ".cjs", ".mjs");
    private static final long MAX_FILE_BYTES = 50 << 20;

    private SourceMapController() {}

    /** Files of other kinds are skipped, so a whole build directory can be sent. */
    public static void upload(Ctx c) {
        try (MultipartForm form = UploadForm.read(c, UploadForm.MAX_BYTES)) {
            if (form == null) {
                return;
            }
            List<MultipartForm.File> files = form.files("files");
            if (files.isEmpty()) {
                c.json(400, GoJson.error("No files uploaded"));
                return;
            }
            List<MultipartForm.File> accepted = files.stream()
                    .filter(file -> EXTENSIONS.contains(GoPath.extension(file.name()))).toList();
            for (MultipartForm.File file : accepted) {
                if (file.size() > MAX_FILE_BYTES) {
                    c.json(400, GoJson.error("File " + file.name() + " exceeds 50MB limit"));
                    return;
                }
            }
            try {
                new SourceMapUpload(AuthContext.projectId(c), ObjectStore.get()).store(accepted);
            } catch (IOException e) {
                c.abortWithError(500, e);
                return;
            }
            c.json(200, Map.of("uploaded", accepted.size()));
        }
    }
}
