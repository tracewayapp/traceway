package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.BodyErrors;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.RequestBody;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.util.GzipReader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Map;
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
    private final boolean gzip;
    private long decodedBytes;
    private long decodedNanos;

    private IngestBody(RequestBody wire, InputStream content, long limit, boolean gzip) {
        this.wire = wire;
        this.content = content;
        this.limit = limit;
        this.gzip = gzip;
    }

    /** {@code UseGzip}: caps the raw and the decompressed body, so gzip cannot raise the limit. */
    static Handler limitedTo(LongSupplier maxBytes) {
        return c -> {
            long limit = maxBytes.getAsLong();
            RequestBody wire = c.requestBody();
            wire.guard(IDLE, TOTAL);
            wire.limit(limit);
            if (!c.header("Content-Encoding").equals("gzip")) {
                new IngestBody(wire, wire.stream(), limit, false).handOn(c);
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
                new IngestBody(wire, content, limit, true).handOn(c);
            }
        };
    }

    private void handOn(Ctx c) throws Exception {
        c.set(KEY, this);
        long before = wire.readNanos();
        try {
            c.next();
        } finally {
            recordWire(wire);
            if (gzip) {
                long network = wire.buffered() ? 0 : wire.readNanos() - before;
                Monitoring.setAttribute("ingest.body.decoded_bytes", decodedBytes);
                Monitoring.setAttribute("ingest.body.gunzip_ms", Math.max(decodedNanos - network, 0) / 1_000_000);
            }
        }
    }

    /** Says on the request span how large the upload was and how long the client took to send it. */
    public static void recordWire(RequestBody wire) {
        long millis = wire.readNanos() / 1_000_000;
        Monitoring.setAttribute("ingest.body.wire_bytes", wire.wireBytes());
        Monitoring.setAttribute("ingest.body.network_ms", millis);
        Monitoring.metricMax("traceway.ingest.body.network_ms", millis, Map.of());
    }

    /** The body behind {@link IngestMiddleware.get().useGzip}. */
    public static IngestBody of(Ctx c) {
        return c.get(KEY);
    }

    /** Reads everything; a body over the limit is a {@link BodyErrors.MaxBytesException}. */
    public byte[] readAll() throws IOException {
        long start = System.nanoTime();
        try {
            byte[] body = readUpTo(content, limit);
            decodedBytes = body.length;
            return body;
        } finally {
            decodedNanos = System.nanoTime() - start;
        }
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
        if (!(error instanceof BodyErrors.MaxBytesException tooLarge) || body == null || !body.wire.drain(body.limit)) {
            return false;
        }
        Bodies.reportDiscarded(c, tooLarge, AuthContext.projectId(c));
        c.header("X-Traceway-Discarded", "body_too_large");
        c.json(200, GoJson.h("discarded", "body_too_large"));
        return true;
    }
}
