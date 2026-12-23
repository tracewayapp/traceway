package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.http.BodyErrors;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.RequestBody;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.util.GzipReader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * The body of the native ingest routes, decompressed when it came gzipped. A page being unloaded cannot wait for a
 * compressor, so plain JSON is taken as it is.
 */
public final class IngestBody {
    static final Duration IDLE = Duration.ofSeconds(20);
    static final Duration TOTAL = RequestBody.DEFAULT_TOTAL;

    private static final String KEY = "ingestBody";

    private final RequestBody wire;
    private final InputStream content;
    private final long limit;

    private IngestBody(RequestBody wire, InputStream content, long limit) {
        this.wire = wire;
        this.content = content;
        this.limit = limit;
    }

    /** {@code UseGzip}: caps the raw and the decompressed body, so gzip cannot raise the limit. */
    static Handler limitedTo(LongSupplier maxBytes) {
        return c -> {
            long limit = maxBytes.getAsLong();
            RequestBody wire = c.requestBody();
            wire.guard(IDLE, TOTAL);
            wire.limit(limit);
            if (!c.header("Content-Encoding").equals("gzip")) {
                c.set(KEY, new IngestBody(wire, wire.stream(), limit));
                c.next();
                return;
            }
            GzipReader content;
            try {
                content = new GzipReader(wire.stream());
            } catch (IOException e) {
                Bodies.rejectIngestBindError(c, e, "Invalid gzip");
                c.abort();
                return;
            }
            try (content) {
                c.set(KEY, new IngestBody(wire, content, limit));
                c.next();
            }
        };
    }

    /** The body behind {@link IngestMiddleware#USE_GZIP}. */
    public static IngestBody of(Ctx c) {
        return c.get(KEY);
    }

    /** Reads everything; a body over the limit is a {@link BodyErrors.MaxBytesException}. */
    public byte[] readAll() throws IOException {
        return readUpTo(content, limit);
    }

    /** Reads the stream to its end, or fails with {@link BodyErrors.MaxBytesException} past {@code max} bytes. */
    public static byte[] readUpTo(InputStream in, long max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[16 << 10];
        int count;
        while ((count = in.read(chunk)) >= 0) {
            if (out.size() + (long) count > max) {
                throw new BodyErrors.MaxBytesException(max);
            }
            out.write(chunk, 0, count);
        }
        return out.toByteArray();
    }

    /**
     * Answers a batch over the size limit as accepted and thrown away: the native SDKs queue a failed batch again whatever
     * the status, and this one would never fit. Returns false when {@code error} is something else, or when the rest of the
     * upload does not end within the limit.
     */
    public static boolean discardOversized(Ctx c, Throwable error) {
        IngestBody body = of(c);
        // A client that reads the answer only after its upload is complete must get to that point.
        if (!(error instanceof BodyErrors.MaxBytesException) || body == null || !body.wire.drain(body.limit)) {
            return false;
        }
        c.header("X-Traceway-Discarded", "body_too_large");
        c.json(200, GoJson.h("discarded", "body_too_large"));
        return true;
    }
}
