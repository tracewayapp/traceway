package com.tracewayapp.traceway.web.otlp;

import com.google.protobuf.Message;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.profiles.v1development.ExportProfilesServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;

/** What there is to know about the batches of a signal to read one. */
enum OtlpSignal {
    TRACES(ExportTraceServiceRequest.getDefaultInstance(), true, "failed to unmarshal protobuf: "),
    LOGS(ExportLogsServiceRequest.getDefaultInstance(), true, "failed to unmarshal protobuf: "),
    METRICS(ExportMetricsServiceRequest.getDefaultInstance(), false, "failed to unmarshal protobuf: "),
    PROFILES(ExportProfilesServiceRequest.getDefaultInstance(), false, "profiling: unmarshal otlp profiles: ");

    private final Message empty;
    private final boolean hexIds;
    private final String complaint;

    OtlpSignal(Message empty, boolean hexIds, String complaint) {
        this.empty = empty;
        this.hexIds = hexIds;
        this.complaint = complaint;
    }

    static OtlpSignal of(Class<?> batch) {
        for (OtlpSignal signal : values()) {
            if (signal.empty.getClass() == batch) {
                return signal;
            }
        }
        throw new IllegalArgumentException(batch + " is not a batch of telemetry");
    }

    Message.Builder newBatch() {
        return empty.newBuilderForType();
    }

    /** Whether its JSON has trace and span ids in hex, where protobuf's JSON has bytes in base64. */
    boolean hexIds() {
        return hexIds;
    }

    /** How the answer to a protobuf body that cannot be read begins. */
    String complaint() {
        return complaint;
    }
}
