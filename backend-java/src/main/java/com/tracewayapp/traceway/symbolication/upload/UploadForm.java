package com.tracewayapp.traceway.symbolication.upload;

import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.http.multipart.MultipartException;
import com.tracewayapp.traceway.http.multipart.MultipartForm;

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

    static MultipartForm read(Ctx c, long maxBytes) {
        c.guardBody(IDLE, TOTAL);
        if (c.requestBody().declaredLength() > maxBytes) {
            throw tooLarge(maxBytes);
        }
        c.limitBody(maxBytes);
        try {
            return read(c);
        } catch (IOException e) {
            // A form cut off by the cap fails in many ways; what the client has to know is the cap.
            if (c.requestBody().tooLarge()) {
                throw tooLarge(maxBytes);
            }
            if (e instanceof MultipartException.TooLarge) {
                throw HttpException.invalid("Too many files in one request; split the upload into smaller batches");
            }
            throw Bodies.unreadable(e, "Failed to parse multipart form");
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

    private static HttpException tooLarge(long maxBytes) {
        return new HttpException(413, "Total upload size exceeds " + (maxBytes >> 20) + "MB");
    }
}
