package com.tracewayapp.traceway.web.multipart;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.util.UrlText;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.BodyErrors;
import com.tracewayapp.traceway.web.RequestBody;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import org.springframework.http.HttpHeaders;

/** The form of a symbol or source map upload, of which the files may be large and the sender slow. */
public final class UploadForm {
    private static final long MAX_BYTES = 250 << 20;
    private static final int MAX_MEMORY = 8 << 20;
    private static final Duration IDLE = Duration.ofSeconds(30);
    private static final Duration TOTAL = Duration.ofMinutes(30);

    private final ApiRequest request;
    private final long maxBytes;

    UploadForm(ApiRequest request) {
        this(request, MAX_BYTES);
    }

    UploadForm(ApiRequest request, long maxBytes) {
        this.request = request;
        this.maxBytes = maxBytes;
    }

    /** Takes in the whole form, or refuses it. The caller closes it, which deletes what was put on disk. */
    public MultipartForm read() {
        RequestBody body = request.body();
        body.guard(IDLE, TOTAL);
        if (body.declaredLength() > maxBytes) {
            throw tooLarge();
        }
        body.limit(maxBytes);
        try {
            return parse(body.stream());
        } catch (IOException e) {
            // A form cut off by the cap fails in many ways; what the client has to know is the cap.
            if (body.tooLarge()) {
                throw tooLarge();
            }
            if (e instanceof MultipartException.TooLarge) {
                throw ApiException.invalid("Too many files in one request; split the upload into smaller batches");
            }
            BodyErrors.Rejection rejection = BodyErrors.classify(e);
            throw rejection == null ? ApiException.badRequest("Failed to parse multipart form")
                    : new ApiException(rejection.status(), rejection.message());
        }
    }

    private MultipartForm parse(InputStream body) throws IOException {
        MultipartForm form = MultipartForm.parse(request.header(HttpHeaders.CONTENT_TYPE), body, MAX_MEMORY);
        try {
            // A bad query string is refused last, so what is wrong with the form is answered before it.
            if (!UrlText.isValidQuery(request.getQueryString() == null ? "" : request.getQueryString())) {
                throw new IOException("invalid query string");
            }
            body.transferTo(OutputStream.nullOutputStream());
            return form;
        } catch (IOException e) {
            form.close();
            throw e;
        }
    }

    private ApiException tooLarge() {
        return new ApiException(413, "Total upload size exceeds " + (maxBytes >> 20) + "MB");
    }
}
