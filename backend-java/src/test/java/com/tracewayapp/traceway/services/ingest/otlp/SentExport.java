package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.Message;

/** An export as an exporter sends it in protobuf. */
record SentExport<T extends Message>(T batch, byte[] protobuf) implements Export<T> {
    SentExport(T batch) {
        this(batch, batch.toByteArray());
    }

    @Override
    public int bytes() {
        return protobuf.length;
    }
}
