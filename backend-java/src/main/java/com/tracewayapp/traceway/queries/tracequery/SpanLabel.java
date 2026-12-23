package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.List;

/** A typed label of a series. */
record SpanLabel(String name, TraceValue value) {
    /** Tells quantiles apart, and buckets of a histogram, as in Tempo. */
    static final String QUANTILE = "p";
    static final String BUCKET = "__bucket";

    /** Identifies a series. Series are answered in the order of their keys. */
    static String key(List<SpanLabel> labels) {
        StringBuilder key = new StringBuilder();
        for (SpanLabel label : labels) {
            key.append(GoStrings.quote(label.name)).append('=').append(GoStrings.quote(label.value.key())).append(',');
        }
        return key.toString();
    }

    /** The labels as a widget shows them, where values of different types stay apart even when their text is the same. */
    static Labels plain(List<SpanLabel> labels) {
        LabelsBuilder plain = new LabelsBuilder(Labels.EMPTY);
        labels.forEach(label -> plain.set(label.name, label.plainValue()));
        return plain.build();
    }

    private String plainValue() {
        String text = value.text();
        return switch (value) {
            // An empty label would be dropped, and the values of different attributes merge.
            case TraceValue.Text _ -> text.isEmpty() ? "#empty" : text.startsWith("#") ? "#" + text : text;
            case TraceValue.Missing _ -> "#nil";
            case TraceValue.Many _ -> "#array:" + value.key();
            case TraceValue.Int _ -> typed("int", text);
            case TraceValue.Decimal _ -> typed("float", text);
            case TraceValue.Flag _ -> typed("bool", text);
            default -> text;
        };
    }

    private String typed(String type, String text) {
        return name.equals(QUANTILE) || name.equals(BUCKET) ? text : "#" + type + ":" + text;
    }
}
