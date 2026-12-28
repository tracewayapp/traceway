package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.models.telemetry.SessionUpsert;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.services.clientmetrics.ClientMetricsPipeline;
import com.tracewayapp.traceway.services.clientmetrics.Observation;
import com.tracewayapp.traceway.services.ingest.ClientSide;
import com.tracewayapp.traceway.symbolicator.Symbolicator;
import com.tracewayapp.traceway.util.Uuids;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecordOrBuilder;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Stores every record and additionally turns the events browser and mobile SDKs emit into the rows the dashboard reads:
 * exception and traceway.message events become issues, and session lifecycle events upsert the session.
 */
final class LogConverter {
    /** What the records of one scope share. */
    private record Batch(Source source, Map<String, String> resource, String resourceSchemaUrl, boolean countsEvents,
            ScopeLogs scope, Map<String, String> scopeAttributes) {
        String scopeName() {
            return scope.getScope().getName();
        }
    }

    private final Symbolicator symbolicator;
    private final Project project;
    private final String clientIp;
    private final boolean clientSide;
    private final Instant ingestedAt = Instant.now();
    private final Supplier<UUID> ids = Uuids.forRows();

    private final List<LogRecord> records = new ArrayList<>();
    private final List<ExceptionStackTrace> exceptions = new ArrayList<>();
    private final Map<UUID, SessionUpsert> sessions = new LinkedHashMap<>();
    private final List<Observation> observations = new ArrayList<>();

    private LogConverter(Symbolicator symbolicator, Project project, String clientIp) {
        this.symbolicator = symbolicator;
        this.project = project;
        this.clientIp = clientIp;
        this.clientSide = ClientSide.is(project);
    }

    static ConvertedLogs convert(Symbolicator symbolicator, Project project, String clientIp,
            ExportLogsServiceRequest request) {
        LogConverter converter = new LogConverter(symbolicator, project, clientIp);
        request.getResourceLogsList().forEach(converter::add);
        return new ConvertedLogs(converter.records, converter.exceptions, List.copyOf(converter.sessions.values()),
                converter.observations);
    }

    private void add(ResourceLogs logs) {
        Source source = Source.of(project, logs.getResource().getAttributesList());
        Map<String, String> resource = normalizedScalars(source.resource());
        // An SDK that aggregates on the device sends these numbers as metrics already.
        boolean countsEvents = clientSide && (resource == null || !ClientMetricsPipeline.AGGREGATED_VALUE
                .equals(resource.get(ClientMetricsPipeline.AGGREGATED_ATTRIBUTE)));
        for (ScopeLogs scope : logs.getScopeLogsList()) {
            Batch batch = new Batch(source, resource, logs.getSchemaUrl(), countsEvents, scope,
                    normalizedScalars(scope.getScope().getAttributesList()));
            scope.getLogRecordsList().forEach(sent -> add(batch, sent));
        }
    }

    private static Map<String, String> normalizedScalars(List<KeyValue> attributes) {
        Map<String, String> scalars = Attributes.scalars(attributes);
        if (scalars != null) {
            AttributeText.normalize(scalars);
        }
        return scalars;
    }

    private void add(Batch batch, LogRecordOrBuilder sent) {
        Map<String, String> attributes = Attributes.scalars(sent.getAttributesList());
        attributes = attributes == null ? new HashMap<>() : attributes;
        String event = sent.getEventName();
        if (event.isEmpty()) {
            event = attributes.getOrDefault(Events.NAME, "");
        } else if (attributes.getOrDefault(Events.NAME, "").isEmpty()) {
            attributes.put(Events.NAME, event);
        }
        AttributeText.normalize(attributes);
        symbolicateInPlace(batch, sent, attributes);

        LogRecord record = record(batch, sent, attributes);
        ExceptionStackTrace exception = null;
        if (event.equals(Events.EXCEPTION) || event.equals(Events.MESSAGE)) {
            LogIssue issue = new LogIssue(batch.source(), clientSide, sent, record, ingestedAt);
            exception = event.equals(Events.EXCEPTION) ? issue.exception(symbolicator) : issue.message();
            if (exception != null) {
                exceptions.add(exception);
            }
        } else if (Events.isSessionEvent(event)) {
            SessionUpsert session = SessionEvent.read(event, batch.source(), sent, record, clientIp, ingestedAt);
            if (session != null) {
                sessions.merge(session.id(), session, SessionEvent::latest);
            }
        }
        // The issue retraces its own formatted trace, as on the span path, so the record is retraced only after the issue
        // was built from what the SDK sent: a trace retraced twice can map its frames again.
        if (LogIssue.retraceAndroid(symbolicator, batch.source(), attributes) && event.equals(Events.EXCEPTION)
                && attributes.containsKey(LogIssue.TYPE)) {
            exception.attributes().put(LogIssue.TYPE, attributes.get(LogIssue.TYPE));
        }
        if (batch.countsEvents()) {
            observations.addAll(BrowserEvents.observations(event, record));
        }
        records.add(record);
    }

    private void symbolicateInPlace(Batch batch, LogRecordOrBuilder sent, Map<String, String> attributes) {
        String trace = attributes.getOrDefault(ExceptionAttributes.STACK_TRACE, "");
        if (trace.isEmpty()) {
            return;
        }
        Source source = batch.source();
        trace = source.symbolicateJs(symbolicator, trace, batch.scopeName(),
                ExceptionAttributes.debugIds(sent.getAttributesList(), source.resource()));
        attributes.put(ExceptionAttributes.STACK_TRACE, source.symbolicateIos(symbolicator, trace));
    }

    private LogRecord record(Batch batch, LogRecordOrBuilder sent, Map<String, String> attributes) {
        int severity = sent.getSeverityNumberValue() & 0xff;
        String severityText = sent.getSeverityText().toUpperCase(Locale.ROOT);
        return new LogRecord(ids.get(), project.id(), SpanTimes.toInstant(timeOf(sent)), hexId(sent.getTraceId(), 16),
                hexId(sent.getSpanId(), 8), sent.getFlags() & 0xff,
                severityText.isEmpty() ? severityName(severity) : severityText, severity, batch.source().serviceName(),
                Attributes.text(sent.getBody()), batch.resourceSchemaUrl(), batch.resource(), batch.scope().getSchemaUrl(),
                batch.scopeName(), batch.scope().getScope().getVersion(), batch.scopeAttributes(), attributes);
    }

    /** When the record happened, or when it was observed, in unsigned nanoseconds. */
    static long timeOf(LogRecordOrBuilder sent) {
        return sent.getTimeUnixNano() == 0 ? sent.getObservedTimeUnixNano() : sent.getTimeUnixNano();
    }

    /** The time a row derived from the record is filed under: the ingest time when the record's own cannot be stored. */
    static Instant storedTime(LogRecordOrBuilder sent, Instant ingestedAt) {
        long time = timeOf(sent);
        return SpanTimes.isStorable(time) ? SpanTimes.toInstant(time) : ingestedAt;
    }

    private static String hexId(ByteString id, int size) {
        return TraceConverter.isId(id, size) ? HexFormat.of().formatHex(id.toByteArray()) : "";
    }

    private static String severityName(int number) {
        return number == 0 ? "" : number <= 4 ? "TRACE" : number <= 8 ? "DEBUG" : number <= 12 ? "INFO"
                : number <= 16 ? "WARN" : number <= 20 ? "ERROR" : "FATAL";
    }
}
