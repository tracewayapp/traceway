package com.tracewayapp.traceway.web.otlp;

import com.google.protobuf.Message;
import com.tracewayapp.traceway.services.ingest.otlp.Export;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.limits.UploadRefusals;
import java.io.IOException;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;

/** An OTLP export and the format it came in, which is also the one of the answer. */
public final class OtlpUpload<T extends Message> implements Export<T> {
    private final ApiRequest request;
    private final OtlpSignal signal;
    private final OtlpFormat format;
    private final byte[] body;
    private @Nullable T batch;

    OtlpUpload(ApiRequest request, OtlpSignal signal, OtlpFormat format, byte[] body) {
        this.request = request;
        this.signal = signal;
        this.format = format;
        this.body = body;
    }

    @Override
    @SuppressWarnings("unchecked")
    public T batch() {
        if (batch == null) {
            try {
                // The resolver has the signal from the type of the batch.
                batch = (T) format.read(body, signal);
            } catch (IOException e) {
                throw UploadRefusals.of(request, e, e.getMessage());
            }
        }
        return batch;
    }

    @Override
    public byte @Nullable [] protobuf() {
        return format == OtlpFormat.PROTOBUF ? body : null;
    }

    @Override
    public int bytes() {
        return body.length;
    }

    public ResponseEntity<byte[]> answer(Message response) {
        return ResponseEntity.ok().contentType(format.mediaType()).body(format.write(response));
    }
}
