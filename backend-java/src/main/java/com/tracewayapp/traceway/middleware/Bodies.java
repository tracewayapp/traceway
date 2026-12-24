package com.tracewayapp.traceway.middleware;

import com.tracewayapp.traceway.http.BodyErrors;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.monitoring.Monitoring;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;

/**
 * Request body caps and the error answers for a body that could not be read
 * ({@code buffer_body.go}, {@code body_error.go}).
 */
public final class Bodies {
    private Bodies() {}

    /** {@code maxAuthBodyBytes}: the anonymous auth endpoints. */
    public static final long MAX_AUTH_BODY_BYTES = 64 << 10;
    /** {@code maxTransactionalBodyBytes}: every transactional route and every dashboard route. */
    public static final long MAX_TRANSACTIONAL_BODY_BYTES = 8 << 20;

    private static final String BUFFERED = "bodyBuffered";

    /** {@code BufferAuthBody}: reads the body (64 KB at most) before anything else may open a transaction. */
    public static final Handler BUFFER_AUTH_BODY = c -> {
        buffer(c, MAX_AUTH_BODY_BYTES);
        c.next();
    };

    /**
     * {@code bufferRequestBody}: reads the whole body into memory under {@code max}. One that is larger, stalls or breaks off
     * ends the request with 413, 408 or 400. A body already buffered is left alone.
     */
    public static void buffer(Ctx c, long max) {
        if (c.bodyEmpty() || c.getBool(BUFFERED)) {
            return;
        }
        c.limitBody(max);
        try {
            c.body();
        } catch (IOException e) {
            throw unreadable(e, "Could not read request body");
        }
        c.set(BUFFERED, true);
    }

    /** Binds the JSON body. One that cannot be read ends the request: 413 or 408 with a fixed message, else 400 with the fallback. */
    public static <T> T bind(Ctx c, Class<T> type, String fallback) {
        try {
            return c.bindJson(type);
        } catch (Binder.BindException e) {
            throw unreadable(e, fallback);
        }
    }

    /** Binds the JSON body as {@link #bind(Ctx, Class, String)}, telling the client what is wrong with it. */
    public static <T> T bind(Ctx c, Class<T> type) {
        try {
            return c.bindJson(type);
        } catch (Binder.BindException e) {
            throw unreadable(e, e.getMessage());
        }
    }

    /** {@code RejectBindError}, for a handler that binds the body itself and often passes the error's own message. */
    public static HttpException unreadable(Throwable err, String fallback) {
        BodyErrors.Rejection rejection = BodyErrors.classify(err);
        return rejection == null ? HttpException.badRequest(fallback) : new HttpException(rejection.status(), rejection.message());
    }

    /**
     * {@code RejectIngestBindError}: as {@link #unreadable} but a stalled body is a 503 with
     * {@code Retry-After: 2}, which OTLP exporters retry.
     */
    public static void rejectIngestBindError(Ctx c, Throwable err, String fallback) {
        BodyErrors.Rejection r = BodyErrors.classify(err);
        reportRejection(c, err, r);
        if (r == null) {
            c.json(400, GoJson.error(fallback));
            return;
        }
        int status = r.status();
        if (status == 408) {
            status = 503;
            c.header("Retry-After", "2");
        }
        c.json(status, GoJson.error(r.message()));
    }

    private static void reportRejection(Ctx c, Throwable err, BodyErrors.Rejection r) {
        String reason = "invalid_body";
        if (r != null && r.status() == 413) {
            reason = "body_too_large";
            reportLimit(err);
        } else if (r != null) {
            reason = "body_too_slow";
        } else if (c.requestBody().cutOff()) {
            reason = "client_aborted";
        }
        Monitoring.setAttribute("ingest.rejection_reason", reason);
        Monitoring.setAttribute("ingest.content_length", c.requestBody().declaredLength());
        Monitoring.count("traceway.ingest.body_rejected", 1, Map.of("reason", reason));
    }

    private static void reportLimit(Throwable err) {
        for (Throwable t = err; t != null; t = t.getCause()) {
            if (t instanceof BodyErrors.MaxBytesException tooLarge) {
                Monitoring.setAttribute("ingest.body_limit_bytes", tooLarge.limit());
                return;
            }
        }
    }

    /** Notes on the request that a batch over the limit was accepted and thrown away. */
    public static void reportDiscarded(Ctx c, BodyErrors.MaxBytesException tooLarge, UUID projectId) {
        Monitoring.setAttribute("ingest.rejection_reason", "body_too_large");
        reportLimit(tooLarge);
        Monitoring.setAttribute("ingest.content_length", c.requestBody().declaredLength());
        Monitoring.setAttribute("ingest.oversized_discarded", "true");
        // Tagged by project: the batches come from one app's SDK, and that is who an alert on this has to name.
        Monitoring.count("traceway.ingest.oversized_discarded", 1, Map.of("project_id", projectId.toString()));
    }
}
