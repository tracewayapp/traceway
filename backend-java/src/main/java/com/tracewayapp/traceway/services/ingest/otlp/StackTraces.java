package com.tracewayapp.traceway.services.ingest.otlp;

import io.opentelemetry.proto.common.v1.KeyValue;
import java.util.List;

/** Builds the stack trace text of an exception from the shapes the instrumentations send it in. */
final class StackTraces {
    private static final String STRUCTURED = "exception.structured_stacktrace.";
    private static final String UNKNOWN = "unknown exception";

    private StackTraces() {}

    /** The trace of exception attributes on a span or an event. */
    static String of(List<KeyValue> attributes) {
        String type = Attributes.string(attributes, "exception.type");
        String message = Attributes.string(attributes, "exception.message");
        List<String> urls = Attributes.stringList(attributes, STRUCTURED + "urls");
        if (!urls.isEmpty()) {
            return honeycombBrowser(type, message, urls, attributes);
        }
        String trace = Attributes.string(attributes, ExceptionAttributes.STACK_TRACE);
        return format(type, message, trace.isEmpty() ? honeycombAndroid(attributes) : trace);
    }

    /** Puts "type: message" above the trace, unless a JVM agent already repeated the class name there. */
    static String format(String type, String message, String trace) {
        String header = type.isEmpty() ? message : message.isEmpty() ? type : type + ": " + message;
        if (trace.isEmpty()) {
            return header.isEmpty() ? UNKNOWN : header;
        }
        boolean repeated = !type.isEmpty() && trace.startsWith(type);
        return header.isEmpty() || repeated ? trace : header + "\n" + trace;
    }

    private static String honeycombBrowser(String type, String message, List<String> urls, List<KeyValue> attributes) {
        List<String> functions = Attributes.stringList(attributes, STRUCTURED + "functions");
        List<Long> lines = Attributes.integerList(attributes, STRUCTURED + "lines");
        List<Long> columns = Attributes.integerList(attributes, STRUCTURED + "columns");
        StringBuilder trace = new StringBuilder();
        String header = format(type, message, "");
        if (!header.equals(UNKNOWN)) {
            trace.append(header).append('\n');
        }
        for (int i = 0; i < urls.size(); i++) {
            String function = at(functions, i, "");
            if (!function.isEmpty()) {
                trace.append(function).append("()\n");
            }
            trace.append("    ").append(urls.get(i)).append(':').append(at(lines, i, 0L)).append(':')
                    .append(at(columns, i, 0L)).append('\n');
        }
        return withoutLastNewlines(trace);
    }

    private static String honeycombAndroid(List<KeyValue> attributes) {
        List<String> classes = Attributes.stringList(attributes, STRUCTURED + "classes");
        List<String> methods = Attributes.stringList(attributes, STRUCTURED + "methods");
        List<String> files = Attributes.stringList(attributes, STRUCTURED + "source_files");
        List<Long> lines = Attributes.integerList(attributes, STRUCTURED + "lines");
        StringBuilder trace = new StringBuilder();
        for (int i = 0; i < classes.size(); i++) {
            trace.append("\tat ").append(classes.get(i)).append('.').append(at(methods, i, "")).append('(')
                    .append(at(files, i, ""));
            long line = at(lines, i, 0L);
            if (line > 0) {
                trace.append(':').append(line);
            }
            trace.append(")\n");
        }
        return withoutLastNewlines(trace);
    }

    private static String withoutLastNewlines(StringBuilder text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '\n') {
            end--;
        }
        return text.substring(0, end);
    }

    private static <T> T at(List<T> items, int index, T missing) {
        return index < items.size() ? items.get(index) : missing;
    }
}
