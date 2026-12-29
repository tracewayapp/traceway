package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.error.UnavailableException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRepository;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionRepository;
import com.tracewayapp.traceway.repositories.telemetry.LogRecordRepository;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryWriteException;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.services.clientmetrics.Sender;
import com.tracewayapp.traceway.services.ingest.ReportEvent;
import com.tracewayapp.traceway.services.ingest.ReportListener;
import com.tracewayapp.traceway.services.notifications.TestServer;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceResponse;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import java.net.ConnectException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OtlpIngestTest {
    private static final ByteString TRACE = ByteString.fromHex("0123456789abcdef0123456789abcdef");
    private static final ByteString SPAN = ByteString.fromHex("0123456789abcdef");
    private static final Sender SENDER = new Sender("203.0.113.7", _ -> "");

    private final List<ReportEvent> told = new ArrayList<>();
    private Db db;
    private Parts parts;
    private Project project;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        TestServer server = new TestServer(directory, Map.of());
        db = server.db;
        parts = Parts.of(db).with(ReportListener.class, told::add);
        project = db.transaction(() -> server.parts.get(ProjectRepository.class).findById(server.project)).orElseThrow();
    }

    private static Span.Builder request(ByteString traceId) {
        long now = Instant.now().getEpochSecond() * 1_000_000_000;
        return Span.newBuilder().setTraceId(traceId).setSpanId(SPAN).setName("GET /users").setKind(Span.SpanKind.SPAN_KIND_SERVER)
                .setStartTimeUnixNano(now).setEndTimeUnixNano(now + 1_000_000)
                .addAttributes(KeyValue.newBuilder().setKey("http.route").setValue(AnyValue.newBuilder().setStringValue("/users")));
    }

    private int sentBytes;

    private ExportTraceServiceResponse store(Span.Builder... spans) throws InterruptedException {
        ScopeSpans.Builder scope = ScopeSpans.newBuilder();
        for (Span.Builder span : spans) {
            scope.addSpans(span);
        }
        var export = new SentExport<>(ExportTraceServiceRequest.newBuilder()
                .addResourceSpans(ResourceSpans.newBuilder().addScopeSpans(scope)).build());
        sentBytes = export.bytes();
        return parts.get(TraceIngestService.class).store(project, export);
    }

    private static Export<ExportLogsServiceRequest> failure() {
        return new SentExport<>(ExportLogsServiceRequest.newBuilder().addResourceLogs(ResourceLogs.newBuilder()
                .addScopeLogs(ScopeLogs.newBuilder()
                .addLogRecords(LogRecord.newBuilder().setEventName(Events.EXCEPTION).addAttributes(KeyValue.newBuilder()
                        .setKey("exception.type").setValue(AnyValue.newBuilder().setStringValue("IOException")))))).build());
    }

    private static TelemetryWriteException passing() {
        return new TelemetryWriteException(new ConnectException("Connection refused"));
    }

    private long count(String table) {
        return db.telemetry().jdbc().sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }

    @Test
    void countsTheSpansItCannotStore() throws Exception {
        ExportTraceServiceResponse answer = store(request(TRACE), request(ByteString.EMPTY));
        assertEquals(1, answer.getPartialSuccess().getRejectedSpans());
        assertEquals("1 spans need valid non-zero trace and span IDs", answer.getPartialSuccess().getErrorMessage());
        assertEquals(1, count("spans_v2"));
        assertEquals(1, told.getFirst().endpointCount());
        assertEquals(sentBytes, told.getFirst().telemetryBytes());
    }

    @Test
    void asksForTheTracesAgainWhenATableIsOutOfReach() {
        parts.with(EndpointRepository.class, _ -> {
            throw passing();
        });
        UnavailableException refusal = assertThrows(UnavailableException.class, () -> store(request(TRACE)));
        assertEquals("error inserting OTEL endpoints: Connection refused", refusal.getMessage());
        assertEquals(1, count("spans_v2"), "the other tables are written all the same");
        assertEquals(List.of(), told);
    }

    @Test
    void asksForTheLogsAgainBeforeItStoresTheirIssues() {
        parts.with(LogRecordRepository.class, _ -> {
            throw passing();
        });
        assertThrows(UnavailableException.class,
                () -> parts.get(LogIngestService.class).store(project, SENDER, failure()));
        assertEquals(0, count("exceptions_v2"));
        assertEquals(List.of(), told);
    }

    @Test
    void doesNotAskAgainForWhatWillNeverFit() {
        parts.with(ExceptionRepository.class, _ -> {
            throw new TelemetryWriteException(new IllegalArgumentException("no such column"));
        });
        IllegalStateException refusal = assertThrows(IllegalStateException.class,
                () -> parts.get(LogIngestService.class).store(project, SENDER, failure()));
        assertEquals("error inserting OTEL exceptions: no such column", refusal.getMessage());
    }
}
