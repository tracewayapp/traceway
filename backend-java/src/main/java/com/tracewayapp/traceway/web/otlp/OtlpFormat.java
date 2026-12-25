package com.tracewayapp.traceway.web.otlp;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.tracewayapp.traceway.util.ProtoJson;
import java.io.IOException;
import org.springframework.http.MediaType;

/** The two encodings of OTLP over HTTP. */
enum OtlpFormat {
    PROTOBUF(MediaType.APPLICATION_PROTOBUF) {
        @Override
        Message read(byte[] body, OtlpSignal signal) throws IOException {
            CodedInputStream input = CodedInputStream.newInstance(body);
            input.setRecursionLimit(MAX_NESTING);
            try {
                Message.Builder batch = signal.newBatch().mergeFrom(input);
                input.checkLastTagWas(0);
                return batch.build();
            } catch (InvalidProtocolBufferException e) {
                throw new UnreadableExportException(signal.complaint() + wireError(e), e);
            }
        }

        @Override
        byte[] write(Message response) {
            return response.toByteArray();
        }
    },
    JSON(MediaType.APPLICATION_JSON) {
        @Override
        Message read(byte[] body, OtlpSignal signal) throws IOException {
            try {
                return merged(body, signal, signal.hexIds());
            } catch (IOException e) {
                if (signal.hexIds()) {
                    return readAsBase64(body, signal);
                }
                throw new UnreadableExportException("failed to unmarshal JSON: " + e.getMessage(), e);
            }
        }

        @Override
        byte[] write(Message response) {
            return ProtoJson.write(response);
        }
    };

    private static final int MAX_NESTING = 10_000;

    private final MediaType mediaType;

    OtlpFormat(MediaType mediaType) {
        this.mediaType = mediaType;
    }

    static OtlpFormat of(String contentType) {
        return contentType.contains("application/x-protobuf") || contentType.contains("application/protobuf") ? PROTOBUF : JSON;
    }

    MediaType mediaType() {
        return mediaType;
    }

    abstract Message read(byte[] body, OtlpSignal signal) throws IOException;

    abstract byte[] write(Message response);

    /** The library has no type for a text that is not UTF-8. */
    private static String wireError(InvalidProtocolBufferException error) {
        return String.valueOf(error.getMessage()).contains("invalid UTF-8")
                ? "string field contains invalid UTF-8" : "proto: cannot parse invalid wire-format data";
    }

    /**
     * Once more, with the hex ids rewritten to base64 first. That is how the Go server reads every document, so it decides
     * what is accepted after all and what the sender is told.
     */
    private static Message readAsBase64(byte[] body, OtlpSignal signal) throws IOException {
        byte[] rewritten;
        try {
            rewritten = HexIds.toBase64(body, signal.newBatch().getDescriptorForType());
        } catch (IOException e) {
            throw new UnreadableExportException("failed to decode OTLP JSON: " + e.getMessage(), e);
        }
        try {
            return merged(rewritten, signal, false);
        } catch (IOException e) {
            throw new UnreadableExportException("failed to unmarshal JSON: " + e.getMessage(), e);
        }
    }

    private static Message merged(byte[] body, OtlpSignal signal, boolean hexIds) throws IOException {
        Message.Builder batch = signal.newBatch();
        ProtoJson.merge(body, batch, hexIds);
        return batch.build();
    }
}
