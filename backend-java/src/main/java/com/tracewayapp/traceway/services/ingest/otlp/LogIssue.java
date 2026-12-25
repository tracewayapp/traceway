package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.services.ingest.hash.ExceptionHash;
import com.tracewayapp.traceway.symbolicator.Symbolicator;
import com.tracewayapp.traceway.util.Uuid5;
import io.opentelemetry.proto.logs.v1.LogRecordOrBuilder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Builds the issue row of an exception or message event. */
record LogIssue(Source source, boolean clientSide, LogRecordOrBuilder sent, LogRecord record, Instant ingestedAt) {
    static final String TYPE = "exception.type";
    private static final String MESSAGE = "exception.message";

    /**
     * The record's stack trace was symbolicated in place already, and the header passes through symbolication, so formatting
     * it afterwards matches the span path. Dart symbolication and R8 retracing read the error line together with the frames,
     * so they run on the formatted trace.
     */
    ExceptionStackTrace exception(Symbolicator symbolicator) {
        Map<String, String> attributes = record.logAttributes();
        String trace = StackTraces.format(attributes.getOrDefault(TYPE, ""), attributes.getOrDefault(MESSAGE, ""),
                attributes.getOrDefault(ExceptionAttributes.STACK_TRACE, ""));
        return row(source.symbolicateDart(symbolicator, source.symbolicateAndroid(symbolicator, trace)), false);
    }

    /** Null for a message without any text. */
    ExceptionStackTrace message() {
        String body = record.body().isEmpty() ? record.logAttributes().getOrDefault(MESSAGE, "") : record.body();
        return body.isEmpty() ? null : row(body, true);
    }

    private ExceptionStackTrace row(String trace, boolean isMessage) {
        String hash = ExceptionHash.of(trace, isMessage);
        Map<String, String> attributes =
                ExceptionAttributes.merged(clientSide ? source.resource() : List.of(), record.logAttributes());
        attributes.remove(Events.NAME);
        if (source.isJs() || source.isAndroid()) {
            attributes.put(ExceptionAttributes.SDK_LANGUAGE, source.language());
        }
        // A retried export carries the same record, so it must map to the same row.
        String identity = String.join("|", "log", Long.toUnsignedString(LogConverter.timeOf(sent)), record.traceId(),
                record.spanId(), hash);
        return new ExceptionStackTrace(
                ExceptionAttributes.exceptionId(sent.getAttributesList(),
                        () -> Uuid5.of(record.projectId(), identity.getBytes(StandardCharsets.UTF_8))),
                record.projectId(), record.traceId(), record.spanId(), "", hash, trace,
                LogConverter.storedTime(sent, ingestedAt), attributes, source.appVersion(), source.serviceName(), isMessage,
                ExceptionAttributes.sessionId(sent.getAttributesList(), source.resource()));
    }

    /**
     * Restores the classes and frames of an R8-obfuscated Android exception on the stored record, which the Logs page, the
     * session timeline and trace correlation read. The type goes on a line of its own above the frames, so one retrace
     * restores both. Returns whether anything changed.
     */
    static boolean retraceAndroid(Symbolicator symbolicator, Source source, Map<String, String> attributes) {
        String trace = attributes.getOrDefault(ExceptionAttributes.STACK_TRACE, "");
        if (trace.isEmpty() || !source.isAndroid()) {
            return false;
        }
        String type = attributes.getOrDefault(TYPE, "");
        if (type.indexOf('\n') >= 0 || type.indexOf('\r') >= 0) {
            type = "";
        }
        String text = type + "\n" + trace;
        String retraced = source.symbolicateAndroid(symbolicator, text);
        int newline = retraced.indexOf('\n');
        if (retraced.equals(text) || newline < 0 || newline == retraced.length() - 1) {
            return false;
        }
        attributes.put(ExceptionAttributes.STACK_TRACE, retraced.substring(newline + 1));
        if (!type.isEmpty() && newline > 0) {
            attributes.put(TYPE, retraced.substring(0, newline));
        }
        return true;
    }
}
