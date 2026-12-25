package com.tracewayapp.traceway.web.otlp;

import com.google.protobuf.Message;
import org.springframework.http.ResponseEntity;

/**
 * An OTLP export: its batch, how large the body was, and the format it came in, which is also the one of the answer.
 *
 * @param bytes the size of the body, decompressed
 */
public record OtlpUpload<T extends Message>(T batch, int bytes, OtlpFormat format) {
    public ResponseEntity<byte[]> answer(Message response) {
        return ResponseEntity.ok().contentType(format.mediaType()).body(format.write(response));
    }
}
