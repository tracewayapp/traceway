package com.tracewayapp.traceway.query.api;

import com.tracewayapp.traceway.query.promql.engine.QueryValue;
import com.tracewayapp.traceway.query.promql.engine.Sample;
import com.tracewayapp.traceway.query.promql.engine.Series;
import com.tracewayapp.traceway.query.promql.histogram.Bucket;
import com.tracewayapp.traceway.query.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.query.promql.labels.Label;
import com.tracewayapp.traceway.query.promql.labels.Labels;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.util.FloatText;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JacksonSerializable;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.jsontype.TypeSerializer;

/** Writes a query result the way Prometheus' HTTP API does: times in seconds, values as strings. */
public record ResultJson(QueryValue value) implements JacksonSerializable {
    @Override
    public void serialize(JsonGenerator out, SerializationContext serializers) {
        switch (value) {
            case QueryValue.Scalar scalar -> point(out, scalar.time(), FloatText.f(scalar.value()));
            case QueryValue.Text text -> point(out, text.time(), ByteText.toValidUtf8(text.value()));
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
    public void serializeWithType(JsonGenerator out, SerializationContext serializers, TypeSerializer type) {
        serialize(out, serializers);
    }

    private static void sample(JsonGenerator out, Sample sample) {
        out.writeStartObject();
        metric(out, sample.metric());
        if (sample.histogram() == null) {
            out.writeName("value");
            point(out, sample.time(), FloatText.f(sample.value()));
        } else {
            out.writeName("histogram");
            point(out, sample.time(), sample.histogram());
        }
        out.writeEndObject();
    }

    private static void series(JsonGenerator out, Series series) {
        out.writeStartObject();
        metric(out, series.metric());
        if (!series.floats().isEmpty()) {
            out.writeArrayPropertyStart("values");
            for (int i = 0; i < series.floats().size(); i++) {
                point(out, series.floats().time(i), FloatText.f(series.floats().value(i)));
            }
            out.writeEndArray();
        }
        if (!series.histograms().isEmpty()) {
            out.writeArrayPropertyStart("histograms");
            for (int i = 0; i < series.histograms().size(); i++) {
                point(out, series.histograms().time(i), series.histograms().value(i));
            }
            out.writeEndArray();
        }
        out.writeEndObject();
    }

    private static void metric(JsonGenerator out, Labels labels) {
        out.writeObjectPropertyStart("metric");
        for (Label label : labels) {
            out.writeStringProperty(ByteText.toValidUtf8(label.name()), ByteText.toValidUtf8(label.value()));
        }
        out.writeEndObject();
    }

    /** Seconds in plain digits: Prometheus clients split the number at its point. */
    private static void time(JsonGenerator out, long millis) {
        BigDecimal seconds = BigDecimal.valueOf(millis, 3).stripTrailingZeros();
        out.writeNumber(seconds.toPlainString());
    }

    private static void point(JsonGenerator out, long millis, String value) {
        out.writeStartArray();
        time(out, millis);
        out.writeString(value);
        out.writeEndArray();
    }

    private static void point(JsonGenerator out, long millis, FloatHistogram histogram) {
        out.writeStartArray();
        time(out, millis);
        out.writeStartObject();
        out.writeStringProperty("count", FloatText.f(histogram.count()));
        out.writeStringProperty("sum", FloatText.f(histogram.sum()));
        boolean hasBuckets = false;
        for (Bucket bucket : histogram.all()) {
            // Empty buckets say nothing.
            if (bucket.count() == 0) {
                continue;
            }
            if (!hasBuckets) {
                out.writeArrayPropertyStart("buckets");
                hasBuckets = true;
            }
            out.writeStartArray();
            out.writeNumber(bucket.lowerInclusive() ? bucket.upperInclusive() ? 3 : 1 : bucket.upperInclusive() ? 0 : 2);
            out.writeString(FloatText.f(bucket.lower()));
            out.writeString(FloatText.f(bucket.upper()));
            out.writeString(FloatText.f(bucket.count()));
            out.writeEndArray();
        }
        if (hasBuckets) {
            out.writeEndArray();
        }
        out.writeEndObject();
        out.writeEndArray();
    }

    /** The labels as a JSON object. */
    public static Map<String, String> object(Labels labels) {
        Map<String, String> object = new LinkedHashMap<>();
        for (Label label : labels) {
            object.put(ByteText.toValidUtf8(label.name()), ByteText.toValidUtf8(label.value()));
        }
        return object;
    }
}
