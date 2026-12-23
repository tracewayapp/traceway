package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promql.labels.Label;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiPredicate;

/**
 * The labels of one line while its pipeline runs. They come in Loki's three kinds: stream labels identify where a line
 * comes from (the service and its OpenTelemetry resource), metadata describes the line itself (its level, trace, scope and
 * attributes), and parsed labels are what the pipeline extracted or set.
 */
final class LineLabels {
    enum Kind { STREAM, METADATA, PARSED }

    record Entry(String value, Kind kind) {}

    static final String SERVICE_NAME = "service_name";
    static final String DETECTED_LEVEL = "detected_level";
    static final String ERROR = "__error__";
    static final String ERROR_DETAILS = "__error_details__";
    static final String UNKNOWN_SERVICE = "unknown_service";

    private final Map<String, Entry> entries = new HashMap<>();

    static LineLabels of(LogLine line) {
        LineLabels labels = new LineLabels();
        String service = line.serviceName().isEmpty() ? UNKNOWN_SERVICE : line.serviceName();
        labels.entries.put(SERVICE_NAME, new Entry(service, Kind.STREAM));
        // The record's own fields come before any attribute, so an attribute named detected.level cannot replace the level
        // SQL filters on.
        labels.add(DETECTED_LEVEL, LogLevel.of(line.severityText(), line.severityNumber()).label(), Kind.METADATA);
        labels.add("severity_text", line.severityText(), Kind.METADATA);
        if (line.severityNumber() > 0) {
            labels.add("severity_number", Integer.toString(line.severityNumber()), Kind.METADATA);
        }
        labels.add("trace_id", line.traceId(), Kind.METADATA);
        labels.add("span_id", line.spanId(), Kind.METADATA);
        labels.add("scope_name", line.scopeName(), Kind.METADATA);
        labels.addAttributes(line.resourceAttributes(), Kind.STREAM);
        labels.addAttributes(line.logAttributes(), Kind.METADATA);
        labels.addAttributes(line.scopeAttributes(), Kind.METADATA);
        return labels;
    }

    /**
     * The label name of an attribute: every byte a label cannot hold becomes an underscore, as Loki does on OTLP ingest, so
     * service.name is service_name.
     */
    static String escape(String name) {
        StringBuilder out = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '_' || LogLexer.isAlphanumeric(c) && (i > 0 || c > '9')) {
                out.append(c);
            } else if (c < 0x80) {
                out.append('_');
            } else {
                int width = Character.charCount(name.codePointAt(i));
                out.repeat('_', GoStrings.utf8Length(name.substring(i, i + width)));
                i += width - 1;
            }
        }
        return out.isEmpty() ? "_" : out.toString();
    }

    static boolean isReserved(String name) {
        return name.equals(ERROR) || name.equals(ERROR_DETAILS) || name.equals(Labels.METRIC_NAME);
    }

    /** The first label of a name wins. An empty value is no label, as in Prometheus. */
    private void add(String name, String value, Kind kind) {
        if (!value.isEmpty()) {
            entries.putIfAbsent(name, new Entry(value, kind));
        }
    }

    /** In key order, so that of two keys with the same label name the same one always wins. */
    private void addAttributes(Map<String, String> attributes, Kind kind) {
        if (attributes.isEmpty()) {
            return;
        }
        Map<String, String> sorted = new TreeMap<>(GoStrings::compare);
        sorted.putAll(attributes);
        sorted.forEach((key, value) -> {
            String name = escape(key);
            add(isReserved(name) ? name + "_extracted" : name, value, kind);
        });
    }

    /** The value of a label, empty without one. */
    String get(String name) {
        Entry entry = entries.get(name);
        return entry == null ? "" : entry.value;
    }

    boolean has(String name) {
        return entries.containsKey(name);
    }

    Map<String, Entry> entries() {
        return entries;
    }

    /** Changes a label or adds a parsed one. */
    void set(String name, String value) {
        if (value.isEmpty()) {
            entries.remove(name);
            return;
        }
        Entry before = entries.get(name);
        entries.put(name, new Entry(value, before == null ? Kind.PARSED : before.kind));
    }

    /** Sets a label as a parsed one, whatever it was before. */
    void replace(String name, String value) {
        entries.put(name, new Entry(value, Kind.PARSED));
    }

    /** One that a parser extracted. When it would overwrite a stream label or metadata, its name gets {@code _extracted}, as in Loki. */
    void extract(String name, String value) {
        String free = isReserved(name) ? name + "_extracted" : name;
        for (Entry entry = entries.get(free); entry != null && entry.kind != Kind.PARSED; entry = entries.get(free)) {
            free += "_extracted";
        }
        set(free, value);
    }

    void remove(String name) {
        entries.remove(name);
    }

    boolean hasError() {
        return has(ERROR);
    }

    /** Only the first error of a line is kept, as in Loki. */
    void fail(LineError error, String details) {
        if (hasError()) {
            return;
        }
        replace(ERROR, error.label);
        if (!details.isEmpty()) {
            replace(ERROR_DETAILS, details);
        }
    }

    Map<String, String> values() {
        Map<String, String> values = HashMap.newHashMap(entries.size());
        entries.forEach((name, entry) -> values.put(name, entry.value));
        return values;
    }

    Labels select(BiPredicate<String, Entry> keep) {
        List<Label> selected = new ArrayList<>(entries.size());
        entries.forEach((name, entry) -> {
            if (keep.test(name, entry)) {
                selected.add(new Label(name, entry.value));
            }
        });
        return Labels.of(selected);
    }

    Labels ofKind(Kind kind) {
        return select((name, entry) -> entry.kind == kind);
    }

    boolean matches(List<Matcher> matchers) {
        for (Matcher matcher : matchers) {
            if (!matcher.matches(get(matcher.name()))) {
                return false;
            }
        }
        return true;
    }
}
