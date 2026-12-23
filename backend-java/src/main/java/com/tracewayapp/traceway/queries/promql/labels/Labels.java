package com.tracewayapp.traceway.queries.promql.labels;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

/** The label set of a series: immutable and sorted by name (in byte order), without duplicate names. */
public final class Labels implements Iterable<Label>, Comparable<Labels> {
    public static final String METRIC_NAME = "__name__";
    public static final String METRIC_TYPE = "__type__";
    public static final String METRIC_UNIT = "__unit__";
    public static final String BUCKET = "le";
    public static final Labels EMPTY = new Labels(new Label[0]);

    private final Label[] entries;
    private int hash;

    Labels(Label[] sorted) {
        this.entries = sorted;
    }

    /** Labels of name, value, name, value...; later duplicates win. */
    public static Labels of(String... pairs) {
        LabelsBuilder builder = new LabelsBuilder(EMPTY);
        for (int i = 0; i < pairs.length; i += 2) {
            builder.set(pairs[i], pairs[i + 1]);
        }
        return builder.build();
    }

    public static Labels of(Collection<Label> labels) {
        Label[] sorted = labels.toArray(Label[]::new);
        Arrays.sort(sorted, (a, b) -> GoStrings.compare(a.name(), b.name()));
        return new Labels(sorted);
    }

    public static Labels of(Map<String, String> map) {
        List<Label> labels = new ArrayList<>(map.size());
        map.forEach((name, value) -> labels.add(new Label(name, value)));
        return of(labels);
    }

    /** The names PromQL drops together when a result is no longer the metric: name, type and unit. */
    public static boolean isMetadata(String name) {
        return name.equals(METRIC_NAME) || name.equals(METRIC_TYPE) || name.equals(METRIC_UNIT);
    }

    /** The value of a label, {@code ""} when the series does not have it. */
    public String get(String name) {
        for (Label label : entries) {
            if (label.name().equals(name)) {
                return label.value();
            }
        }
        return "";
    }

    public boolean has(String name) {
        for (Label label : entries) {
            if (label.name().equals(name)) {
                return true;
            }
        }
        return false;
    }

    public int size() {
        return entries.length;
    }

    public boolean isEmpty() {
        return entries.length == 0;
    }

    public String metricName() {
        return get(METRIC_NAME);
    }

    /** The labels without name, type and unit. */
    public Labels withoutMetadata() {
        for (Label label : entries) {
            if (isMetadata(label.name())) {
                return filter(l -> !isMetadata(l.name()));
            }
        }
        return this;
    }

    public Labels filter(Predicate<Label> keep) {
        List<Label> kept = new ArrayList<>(entries.length);
        for (Label label : entries) {
            if (keep.test(label)) {
                kept.add(label);
            }
        }
        return new Labels(kept.toArray(Label[]::new));
    }

    /** Only the named labels, or all but them. */
    public Labels matching(boolean on, Collection<String> names) {
        return filter(l -> names.contains(l.name()) == on);
    }

    public Map<String, String> toMap() {
        Map<String, String> map = new TreeMap<>(GoStrings::compare);
        for (Label label : entries) {
            map.put(label.name(), label.value());
        }
        return map;
    }

    @Override
    public Iterator<Label> iterator() {
        return Arrays.asList(entries).iterator();
    }

    Label[] entries() {
        return entries;
    }

    @Override
    public int compareTo(Labels other) {
        int n = Math.min(entries.length, other.entries.length);
        for (int i = 0; i < n; i++) {
            int c = GoStrings.compare(entries[i].name(), other.entries[i].name());
            if (c == 0) {
                c = GoStrings.compare(entries[i].value(), other.entries[i].value());
            }
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(entries.length, other.entries.length);
    }

    @Override
    public boolean equals(Object o) {
        return this == o || o instanceof Labels l && hashCode() == l.hashCode() && Arrays.equals(entries, l.entries);
    }

    @Override
    public int hashCode() {
        if (hash == 0) {
            hash = Arrays.hashCode(entries);
        }
        return hash;
    }

    /** Prometheus' own hash of a label set (xxHash64 of its length-prefixed strings), which {@code limit_ratio} samples by. */
    public long prometheusHash() {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (Label label : entries) {
            writeString(out, label.name());
            writeString(out, label.value());
        }
        return XxHash64.hash(out.toByteArray());
    }

    private static void writeString(java.io.ByteArrayOutputStream out, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 255) {
            out.write(bytes.length);
        } else {
            out.write(255);
            out.write(bytes.length);
            out.write(bytes.length >> 8);
            out.write(bytes.length >> 16);
        }
        out.writeBytes(bytes);
    }

    /** Any text but the empty one names a label, unless it is not UTF-8. */
    public static boolean isValidName(String name) {
        return !name.isEmpty() && GoStrings.isValidUtf8(name);
    }

    /** {@code [a-zA-Z_][a-zA-Z0-9_]*}: a label name PromQL can write without quotes. */
    public static boolean isLegacyName(String name) {
        if (name.isEmpty()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_' || c >= '0' && c <= '9' && i > 0)) {
                return false;
            }
        }
        return true;
    }

    /** {@code [a-zA-Z_:][a-zA-Z0-9_:]*}: a metric name PromQL can write without quotes. */
    public static boolean isLegacyMetricName(String name) {
        return !name.isEmpty() && isLegacyName(name.replace(':', '_'));
    }

    /** {@code {a="b", c="d"}} with names quoted when PromQL needs it. */
    @Override
    public String toString() {
        StringBuilder out = new StringBuilder("{");
        for (Label label : entries) {
            if (out.length() > 1) {
                out.append(", ");
            }
            out.append(isLegacyName(label.name()) ? label.name() : GoStrings.quote(label.name()));
            out.append('=').append(GoStrings.quote(label.value()));
        }
        return out.append('}').toString();
    }
}
