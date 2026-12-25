package com.tracewayapp.traceway.web.limits;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.BodyJson;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.util.GzipReader;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.BodyErrors;
import com.tracewayapp.traceway.web.RequestBody;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;

/**
 * The body of an upload, decompressed when it came gzipped. A page being unloaded cannot wait for a compressor, so plain
 * JSON is taken as it is. The limit holds for the compressed and for the decompressed body, so gzip cannot raise it.
 */
public final class UploadBody {
    /** Caps an OTLP body. */
    public static final long MAX_OTLP_BYTES = 10 << 20;
    public static final Duration OTLP_IDLE = Duration.ofSeconds(20);
    public static final Duration OTLP_TOTAL = Duration.ofMinutes(2);
    static final Duration IDLE = Duration.ofSeconds(20);
    static final Duration TOTAL = RequestBody.DEFAULT_TOTAL;

    private final ApiRequest request;
    private final long limit;
    /** What a read notes belongs on the span of the request, not on the one a controller times it with. */
    private final Context requestContext = Context.current();
    private int size;

    UploadBody(ApiRequest request, long limit) {
        this.request = request;
        this.limit = limit;
    }

    /** Reads everything; a body over the limit is a {@link BodyErrors.MaxBytesException}. */
    public byte[] read() throws IOException {
        try (Scope _ = requestContext.makeCurrent()) {
            byte[] body = readDecompressed();
            size = body.length;
            return body;
        }
    }

    private byte[] readDecompressed() throws IOException {
        RequestBody wire = request.body();
        wire.guard(IDLE, TOTAL);
        wire.limit(limit);
        try {
            return request.header(HttpHeaders.CONTENT_ENCODING).equals("gzip")
                    ? decompress(wire) : readUpTo(wire.stream(), limit);
        } finally {
            recordWire(wire);
        }
    }

    /** How many bytes were read, decompressed. */
    public int size() {
        return size;
    }

    /** Reads everything, or refuses the request. */
    public byte[] bytes(String complaint) {
        try {
            return read();
        } catch (IOException e) {
            throw refusal(e, complaint);
        }
    }

    /** Reads JSON, or refuses the request with what is wrong with it. */
    public <T> T json(Class<T> type) {
        try {
            return BodyJson.decode(read(), type);
        } catch (IOException | BodyJson.UnreadableBodyException e) {
            throw refusal(e, e.getMessage());
        }
    }

    /** What the sender is told about a body that was not read, see {@link UploadRefusals#of}. */
    public ApiException refusal(Throwable error, String message) {
        return UploadRefusals.of(request, error, message);
    }

    private byte[] decompress(RequestBody wire) throws IOException {
        long start = System.nanoTime();
        long alreadyRead = wire.readNanos();
        try (GzipReader content = open(wire)) {
            byte[] body = readUpTo(content, limit);
            Monitoring.setAttribute("ingest.body.decoded_bytes", body.length);
            return body;
        } finally {
            long network = wire.buffered() ? 0 : wire.readNanos() - alreadyRead;
            Monitoring.setAttribute("ingest.body.gunzip_ms", Math.max(System.nanoTime() - start - network, 0) / 1_000_000);
        }
    }

    private GzipReader open(RequestBody wire) {
        try {
            return new GzipReader(wire.stream());
        } catch (IOException e) {
            throw UploadRefusals.of(request, e, "Invalid gzip");
        }
    }

    /**
     * Whether a batch over the size limit can be answered as accepted and thrown away. The native SDKs queue a failed batch
     * again whatever the status, and this one would never fit. False when {@code error} is something else, or when the rest
     * of the upload does not end within the limit.
     */
    public boolean discarded(Throwable error, UUID projectId) {
        // A client that reads the answer only after its upload is complete must get to that point.
        if (!(error instanceof BodyErrors.MaxBytesException tooLarge) || !request.body().drain(limit)) {
            return false;
        }
        UploadRefusals.reportDiscarded(request, tooLarge, projectId);
        return true;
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

    /** Says on the request span how large the upload was and how long the client took to send it. */
    public static void recordWire(RequestBody wire) {
        long millis = wire.readNanos() / 1_000_000;
        Monitoring.setAttribute("ingest.body.wire_bytes", wire.wireBytes());
        Monitoring.setAttribute("ingest.body.network_ms", millis);
        Monitoring.metricMax("traceway.ingest.body.network_ms", millis, Map.of());
    }
}
