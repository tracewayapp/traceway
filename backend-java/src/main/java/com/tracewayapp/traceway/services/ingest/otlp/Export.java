package com.tracewayapp.traceway.services.ingest.otlp;

import org.jspecify.annotations.Nullable;

/** An upload of telemetry as it was sent. */
public interface Export<T> {
    /** The export, read when it is first asked for. One that cannot be read is refused. */
    T batch();

    /** The bytes of the batch when they are protobuf, which nobody checked; null when it came as JSON. */
    byte @Nullable [] protobuf();

    /** The size of the upload, decompressed. */
    int bytes();
}
