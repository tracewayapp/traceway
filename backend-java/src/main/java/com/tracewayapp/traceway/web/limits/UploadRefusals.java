package com.tracewayapp.traceway.web.limits;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.BodyErrors;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;

/** What an uploading client is told when its body cannot be read, and what the monitoring learns about it. */
public final class UploadRefusals {
    private UploadRefusals() {}

    /**
     * As for any other body, except that a slow one answers 503 with {@code Retry-After}: OTLP exporters send a batch again
     * after a 503 and drop it after a 408.
     *
     * @param message for a body that arrived and is not what it should be
     */
    public static ApiException of(ApiRequest request, Throwable error, String message) {
        BodyErrors.Rejection rejection = BodyErrors.classify(error);
        report(request, error, rejection);
        if (rejection == null) {
            return ApiException.badRequest(message);
        }
        return rejection.status() == 408 ? new ApiException(503, rejection.message()).with(HttpHeaders.RETRY_AFTER, "2")
                : new ApiException(rejection.status(), rejection.message());
    }

    private static void report(ApiRequest request, Throwable error, BodyErrors.Rejection rejection) {
        String reason = "invalid_body";
        if (rejection != null && rejection.status() == 413) {
            reason = "body_too_large";
            reportLimit(error);
        } else if (rejection != null) {
            reason = "body_too_slow";
        } else if (request.body().cutOff()) {
            reason = "client_aborted";
        }
        Monitoring.setAttribute("ingest.rejection_reason", reason);
        Monitoring.setAttribute("ingest.content_length", request.body().declaredLength());
        Monitoring.count("traceway.ingest.body_rejected", 1, Map.of("reason", reason));
    }

    private static void reportLimit(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof BodyErrors.MaxBytesException tooLarge) {
                Monitoring.setAttribute("ingest.body_limit_bytes", tooLarge.limit());
                return;
            }
        }
    }

    /** Tagged by project: the batches come from one app's SDK, and that is who an alert on this has to name. */
    static void reportDiscarded(ApiRequest request, BodyErrors.MaxBytesException tooLarge, UUID projectId) {
        Monitoring.setAttribute("ingest.rejection_reason", "body_too_large");
        reportLimit(tooLarge);
        Monitoring.setAttribute("ingest.content_length", request.body().declaredLength());
        Monitoring.setAttribute("ingest.oversized_discarded", "true");
        Monitoring.count("traceway.ingest.oversized_discarded", 1, Map.of("project_id", projectId.toString()));
    }
}
