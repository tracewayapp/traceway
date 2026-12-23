package com.tracewayapp.traceway.symbolication.upload;

import com.tracewayapp.traceway.http.BodyErrors;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.http.multipart.MultipartException;
import com.tracewayapp.traceway.http.multipart.MultipartForm;
import com.tracewayapp.traceway.json.GoJson;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;

/** Reads the form of a symbol file upload ({@code multipart_upload.go}). */
final class UploadForm {
    static final long MAX_BYTES = 250 << 20;
    private static final int MAX_MEMORY = 8 << 20;
    private static final Duration IDLE = Duration.ofSeconds(30);
    private static final Duration TOTAL = Duration.ofMinutes(30);

    private UploadForm() {}

    /** Null after answering what is wrong with the body. */
    static MultipartForm read(Ctx c, long maxBytes) {
        c.guardBody(IDLE, TOTAL);
        if (c.requestBody().declaredLength() > maxBytes) {
            tooLarge(c, maxBytes);
            return null;
        }
        c.limitBody(maxBytes);
        try {
            return read(c);
        } catch (IOException e) {
            BodyErrors.Rejection rejection = BodyErrors.classify(e);
            // A form cut off by the cap fails in many ways; what the client has to know is the cap.
            if (c.requestBody().tooLarge()) {
                tooLarge(c, maxBytes);
            } else if (e instanceof MultipartException.TooLarge) {
                c.json(422, GoJson.error("Too many files in one request; split the upload into smaller batches"));
            } else if (rejection != null) {
                c.json(rejection.status(), GoJson.error(rejection.message()));
            } else {
                c.json(400, GoJson.error("Failed to parse multipart form"));
            }
            return null;
        }
    }

    private static MultipartForm read(Ctx c) throws IOException {
        InputStream body = c.bodyStream();
        MultipartForm form = MultipartForm.parse(c.header("Content-Type"), body, MAX_MEMORY);
        try {
            // Go reads the query with the form, and refuses the upload for it only after the form.
            if (!GoUrl.isValidQuery(c.rawQuery())) {
                throw new IOException("invalid query string");
            }
            body.transferTo(OutputStream.nullOutputStream());
            return form;
        } catch (IOException e) {
            form.close();
            throw e;
        }
    }

    private static void tooLarge(Ctx c, long maxBytes) {
        c.json(413, GoJson.error("Total upload size exceeds " + (maxBytes >> 20) + "MB"));
    }
}
