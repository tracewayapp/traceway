package com.tracewayapp.traceway.web.otlp;

import com.google.protobuf.ByteString;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.trace.v1.Span;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OtlpFormatTest {
    private static final byte[] TRUNCATED = {0x0a, 0x05, 0x01};

    private static Span span(String json) throws IOException {
        byte[] body = ("{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[" + json + "]}]}]}").getBytes(StandardCharsets.UTF_8);
        ExportTraceServiceRequest batch = (ExportTraceServiceRequest) OtlpFormat.JSON.read(body, OtlpSignal.TRACES);
        return batch.getResourceSpans(0).getScopeSpans(0).getSpans(0);
    }

    private static String refusal(OtlpFormat format, byte[] body, OtlpSignal signal) {
        return assertThrows(UnreadableExportException.class, () -> format.read(body, signal)).getMessage();
    }

    @ParameterizedTest
    @CsvSource({"application/x-protobuf, PROTOBUF", "application/protobuf; charset=utf-8, PROTOBUF", "application/json, JSON",
            "'', JSON"})
    void isNamedByTheContentType(String contentType, OtlpFormat format) {
        assertEquals(format, OtlpFormat.of(contentType));
    }

    @Test
    void readsHexIdsInJson() throws Exception {
        Span span = span("{\"traceId\":\"0123456789abcdef0123456789ABCDEF\",\"span_id\":\"0123456789abcdef\",\"name\":\"checkout\"}");
        assertEquals(ByteString.fromHex("0123456789abcdef0123456789abcdef"), span.getTraceId());
        assertEquals(ByteString.fromHex("0123456789abcdef"), span.getSpanId());
        assertEquals("checkout", span.getName());
    }

    @Test
    void saysWhatIsWrongWithABody() {
        assertEquals("failed to unmarshal protobuf: proto: cannot parse invalid wire-format data",
                refusal(OtlpFormat.PROTOBUF, TRUNCATED, OtlpSignal.LOGS));
        assertEquals("profiling: unmarshal otlp profiles: proto: cannot parse invalid wire-format data",
                refusal(OtlpFormat.PROTOBUF, TRUNCATED, OtlpSignal.PROFILES));
        assertEquals("failed to decode OTLP JSON: invalid hexadecimal traceId", refusal(OtlpFormat.JSON,
                "{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[{\"traceId\":\"xyz\"}]}]}]}".getBytes(StandardCharsets.UTF_8),
                OtlpSignal.TRACES));
    }

    /** "[" opens a list in JSON and a group in the wire format. */
    @Test
    void refusesWhatIsNestedTooDeeply() {
        byte[] body = ("{\"resourceSpans\":" + "[".repeat(200_000)).getBytes(StandardCharsets.UTF_8);
        assertEquals("failed to unmarshal protobuf: proto: cannot parse invalid wire-format data",
                refusal(OtlpFormat.PROTOBUF, body, OtlpSignal.TRACES));
        assertEquals("failed to decode OTLP JSON: exceeded max depth", refusal(OtlpFormat.JSON, body, OtlpSignal.TRACES));
        assertEquals("failed to unmarshal JSON: proto: exceeded max recursion depth",
                refusal(OtlpFormat.JSON, body, OtlpSignal.METRICS));
    }

    private static OtlpUpload<ExportMetricsServiceRequest> upload(OtlpFormat format) {
        return new OtlpUpload<>(null, OtlpSignal.METRICS, format, new byte[0]);
    }

    @Test
    void answersInTheFormatOfTheRequest() {
        ExportMetricsServiceRequest empty = ExportMetricsServiceRequest.getDefaultInstance();
        assertEquals("{}", new String(upload(OtlpFormat.JSON).answer(empty).getBody(), StandardCharsets.UTF_8));
        assertEquals("application/x-protobuf",
                upload(OtlpFormat.PROTOBUF).answer(empty).getHeaders().getContentType().toString());
    }
}
