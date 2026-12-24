package com.tracewayapp.traceway.ingest.otlp;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.tracewayapp.traceway.http.BodyErrors;
import com.tracewayapp.traceway.http.BodyErrors;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.RequestBody;
import com.tracewayapp.traceway.ingest.IngestBody;
import com.tracewayapp.traceway.ingest.IngestMiddleware;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.util.GzipReader;
import com.tracewayapp.traceway.util.ProtoJson;

import java.io.IOException;

/** OTLP over HTTP: protobuf or JSON, plain or gzipped, answered in the format it came in. */
public final class OtlpHttp {
    private static final int MAX_NESTING = 10_000;
    private static final String PROTOBUF = "application/x-protobuf";

    /** An export that cannot be read. The message is what the sender is told. */
    static final class UnreadableException extends IOException {
        UnreadableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record Decoded<T>(T request, int bytes) {}

    private OtlpHttp() {}

    /** Reads the body, bounding both the raw and the decompressed size, so gzip cannot raise the limit. */
    public static byte[] readBody(Ctx c, long maxBytes) throws IOException {
        RequestBody body = c.requestBody();
        body.guard(IngestMiddleware.OTLP_IDLE, IngestMiddleware.OTLP_TOTAL);
        body.limit(maxBytes);
        boolean readAhead = body.buffered();
        try {
            return decompressed(c, body, maxBytes);
        } finally {
            if (!readAhead && !body.empty()) {
                IngestBody.recordWire(body);
            }
        }
    }

    private static byte[] decompressed(Ctx c, RequestBody body, long maxBytes) throws IOException {
        if (!c.header("Content-Encoding").equalsIgnoreCase("gzip")) {
            return body.buffer();
        }
        try (GzipReader content = openGzip(body)) {
            return IngestBody.readUpTo(content, maxBytes);
        }
    }

    private static GzipReader openGzip(RequestBody body) throws IOException {
        try {
            return new GzipReader(body.stream());
        } catch (GzipReader.GzipException | BodyErrors.BodyCutOffException e) {
            throw new UnreadableException("failed to create gzip reader: " + e.getMessage(), e);
        }
    }

    /** @param hexIds OTLP/JSON writes the trace and span ids of this signal as hex */
    static <T extends Message> Decoded<T> decode(Ctx c, long maxBytes, T prototype, boolean hexIds) throws IOException {
        return decode(c, maxBytes, prototype, hexIds, "failed to unmarshal protobuf: ");
    }

    /** @param complaint how the answer to a protobuf body that cannot be read begins */
    @SuppressWarnings("unchecked")
    public static <T extends Message> Decoded<T> decode(Ctx c, long maxBytes, T prototype, boolean hexIds, String complaint)
            throws IOException {
        byte[] body = readBody(c, maxBytes);
        Message.Builder request = prototype.newBuilderForType();
        if (isProtobuf(c)) {
            CodedInputStream input = CodedInputStream.newInstance(body);
            input.setRecursionLimit(MAX_NESTING);
            try {
                request.mergeFrom(input);
                input.checkLastTagWas(0);
            } catch (InvalidProtocolBufferException e) {
                throw new UnreadableException(complaint + wireError(e), e);
            }
        } else {
            request = mergeJson(body, request, hexIds);
        }
        return new Decoded<>((T) request.build(), body.length);
    }

    /** protobuf-go's words; the Java library has no type for a text that is not UTF-8. */
    private static String wireError(InvalidProtocolBufferException e) {
        return String.valueOf(e.getMessage()).contains("invalid UTF-8")
                ? "string field contains invalid UTF-8"
                : "proto: cannot parse invalid wire-format data";
    }

    /**
     * Go rewrites the hex ids of traces and logs to base64 before it reads the document, and what it accepts and complains
     * about follows from both steps. They run here only for a document that does not read directly.
     */
    private static Message.Builder mergeJson(byte[] body, Message.Builder request, boolean hexIds) throws UnreadableException {
        try {
            ProtoJson.merge(body, request, hexIds);
            return request;
        } catch (IOException e) {
            if (!hexIds) {
                throw new UnreadableException("failed to unmarshal JSON: " + e.getMessage(), e);
            }
        }
        byte[] rewritten;
        try {
            rewritten = HexIds.toBase64(body, request.getDescriptorForType());
        } catch (IOException e) {
            throw new UnreadableException("failed to decode OTLP JSON: " + e.getMessage(), e);
        }
        try {
            Message.Builder fresh = request.getDefaultInstanceForType().newBuilderForType();
            ProtoJson.merge(rewritten, fresh, false);
            return fresh;
        } catch (IOException e) {
            throw new UnreadableException("failed to unmarshal JSON: " + e.getMessage(), e);
        }
    }

    public static boolean isProtobuf(Ctx c) {
        String type = c.header("Content-Type");
        return type.contains(PROTOBUF) || type.contains("application/protobuf");
    }

    /** Answers an export whose body could not be read. */
    public static void reject(Ctx c, IOException error) {
        if (error instanceof BodyErrors.MaxBytesException) {
            c.json(413, GoJson.error("request body exceeds the size limit"));
        } else {
            Bodies.rejectIngestBindError(c, error, error.getMessage());
        }
    }

    public static void respond(Ctx c, Message response) {
        if (isProtobuf(c)) {
            c.data(200, PROTOBUF, response.toByteArray());
        } else {
            c.data(200, "application/json", ProtoJson.write(response));
        }
    }
}
