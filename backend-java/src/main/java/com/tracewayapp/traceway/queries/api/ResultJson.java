package com.tracewayapp.traceway.queries.api;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializable;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.jsontype.TypeSerializer;
import com.tracewayapp.traceway.queries.promql.engine.QueryValue;
import com.tracewayapp.traceway.queries.promql.engine.Sample;
import com.tracewayapp.traceway.queries.promql.engine.Series;
import com.tracewayapp.traceway.queries.promql.histogram.Bucket;
import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.labels.Label;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.util.GoFloat;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.math.BigDecimal;
import java.util.Map;

/** Writes a query result the way Prometheus' HTTP API does: times in seconds, values as strings. */
record ResultJson(QueryValue value) implements JsonSerializable {
    @Override
    public void serialize(JsonGenerator out, SerializerProvider serializers) throws IOException {
        switch (value) {
            case QueryValue.Scalar scalar -> point(out, scalar.time(), GoFloat.f(scalar.value()));
            case QueryValue.Text text -> point(out, text.time(), GoStrings.toValidUtf8(text.value()));
            case QueryValue.Vector vector -> {
                out.writeStartArray();
                for (Sample sample : vector.samples()) {
                    sample(out, sample);
                }
                out.writeEndArray();
            }
            case QueryValue.Matrix matrix -> {
                out.writeStartArray();
                for (Series series : matrix.series()) {
                    series(out, series);
                }
                out.writeEndArray();
            }
        }
    }

    @Override
    public void serializeWithType(JsonGenerator out, SerializerProvider serializers, TypeSerializer type) throws IOException {
        serialize(out, serializers);
    }

    private static void sample(JsonGenerator out, Sample sample) throws IOException {
        out.writeStartObject();
        metric(out, sample.metric());
        if (sample.histogram() == null) {
            out.writeFieldName("value");
            point(out, sample.time(), GoFloat.f(sample.value()));
        } else {
            out.writeFieldName("histogram");
            point(out, sample.time(), sample.histogram());
        }
        out.writeEndObject();
    }

    private static void series(JsonGenerator out, Series series) throws IOException {
        out.writeStartObject();
        metric(out, series.metric());
        if (!series.floats().isEmpty()) {
            out.writeArrayFieldStart("values");
            for (int i = 0; i < series.floats().size(); i++) {
                point(out, series.floats().time(i), GoFloat.f(series.floats().value(i)));
            }
            out.writeEndArray();
        }
        if (!series.histograms().isEmpty()) {
            out.writeArrayFieldStart("histograms");
            for (int i = 0; i < series.histograms().size(); i++) {
                point(out, series.histograms().time(i), series.histograms().value(i));
            }
            out.writeEndArray();
        }
        out.writeEndObject();
    }

    private static void metric(JsonGenerator out, Labels labels) throws IOException {
        out.writeObjectFieldStart("metric");
        for (Label label : labels) {
            out.writeStringField(GoStrings.toValidUtf8(label.name()), GoStrings.toValidUtf8(label.value()));
        }
        out.writeEndObject();
    }

    /** Seconds in plain digits: Prometheus clients split the number at its point. */
    private static void time(JsonGenerator out, long millis) throws IOException {
        BigDecimal seconds = BigDecimal.valueOf(millis, 3).stripTrailingZeros();
        out.writeNumber(seconds.toPlainString());
    }

    private static void point(JsonGenerator out, long millis, String value) throws IOException {
        out.writeStartArray();
        time(out, millis);
        out.writeString(value);
        out.writeEndArray();
    }

    private static void point(JsonGenerator out, long millis, FloatHistogram histogram) throws IOException {
        out.writeStartArray();
        time(out, millis);
        out.writeStartObject();
        out.writeStringField("count", GoFloat.f(histogram.count()));
        out.writeStringField("sum", GoFloat.f(histogram.sum()));
        boolean hasBuckets = false;
        for (Bucket bucket : histogram.all()) {
            // Empty buckets say nothing.
            if (bucket.count() == 0) {
                continue;
            }
            if (!hasBuckets) {
                out.writeArrayFieldStart("buckets");
                hasBuckets = true;
            }
            out.writeStartArray();
            out.writeNumber(bucket.lowerInclusive() ? bucket.upperInclusive() ? 3 : 1 : bucket.upperInclusive() ? 0 : 2);
            out.writeString(GoFloat.f(bucket.lower()));
            out.writeString(GoFloat.f(bucket.upper()));
            out.writeString(GoFloat.f(bucket.count()));
            out.writeEndArray();
        }
        if (hasBuckets) {
            out.writeEndArray();
        }
        out.writeEndObject();
        out.writeEndArray();
    }

    /** The labels as a JSON object. */
    static Map<String, String> object(Labels labels) {
        Map<String, String> object = new LinkedHashMap<>();
        for (Label label : labels) {
            object.put(GoStrings.toValidUtf8(label.name()), GoStrings.toValidUtf8(label.value()));
        }
        return object;
    }
}
