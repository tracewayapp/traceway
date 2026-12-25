package com.tracewayapp.traceway.query.traceql;

import com.tracewayapp.traceway.json.ComparedJson;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.query.text.QueryDuration;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.util.FloatText;
import io.opentelemetry.proto.common.v1.AnyValue;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** A typed value of TraceQL. */
sealed interface TraceValue {
    /** What a span without the attribute has. */
    Missing MISSING = new Missing();

    record Missing() implements TraceValue {}

    record Text(String value) implements TraceValue {}

    record Flag(boolean value) implements TraceValue {}

    /** unset, ok or error by its OTLP number. */
    record Status(long code) implements TraceValue {
        private static final List<String> NAMES = List.of("unset", "ok", "error");
    }

    /** unspecified, internal, server, client, producer or consumer by its OTLP number. */
    record Kind(long code) implements TraceValue {
        private static final List<String> NAMES = List.of("unspecified", "internal", "server", "client", "producer", "consumer");
    }

    record Many(List<TraceValue> values) implements TraceValue {}

    /** What can be ordered, computed with and aggregated. */
    sealed interface Numeric extends TraceValue {
        double asDouble();

        /** The value as a sample: a duration in seconds. */
        default double sample() {
            return asDouble();
        }
    }

    record Int(long value) implements Numeric {
        @Override
        public double asDouble() {
            return value;
        }
    }

    record Decimal(double value) implements Numeric {
        @Override
        public double asDouble() {
            return value;
        }
    }

    record Elapsed(long nanos) implements Numeric {
        @Override
        public double asDouble() {
            return nanos;
        }

        @Override
        public double sample() {
            return QueryDuration.seconds(nanos);
        }
    }

    static TraceValue of(AnyValue value) {
        return switch (value.getValueCase()) {
            case STRING_VALUE -> new Text(value.getStringValue());
            case INT_VALUE -> new Int(value.getIntValue());
            case DOUBLE_VALUE -> new Decimal(value.getDoubleValue());
            case BOOL_VALUE -> new Flag(value.getBoolValue());
            case BYTES_VALUE -> new Text(Base64.getEncoder().encodeToString(value.getBytesValue().toByteArray()));
            case ARRAY_VALUE -> new Many(value.getArrayValue().getValuesList().stream().map(TraceValue::of).toList());
            case KVLIST_VALUE -> new Text(ComparedJson.text(AttributeText.value(value)));
            default -> MISSING;
        };
    }

    default boolean isMissing() {
        return this instanceof Missing;
    }

    default boolean isTrue() {
        return this instanceof Flag(boolean value) && value;
    }

    /** The value as a label. */
    default String text() {
        return switch (this) {
            case Missing _ -> "nil";
            case Text(String value) -> value;
            case Int(long value) -> Long.toString(value);
            case Decimal(double value) -> FloatText.g(value);
            case Flag(boolean value) -> Boolean.toString(value);
            case Elapsed(long nanos) -> QueryDuration.format(nanos);
            case Status(long code) -> name(Status.NAMES, code);
            case Kind(long code) -> name(Kind.NAMES, code);
            case Many _ -> ComparedJson.text(json());
        };
    }

    private static String name(List<String> names, long code) {
        return code >= 0 && code < names.size() ? names.get((int) code) : Long.toString(code);
    }

    private Object json() {
        return switch (this) {
            case Missing _ -> null;
            case Int(long value) -> value;
            case Decimal(double value) when Double.isFinite(value) -> value;
            case Flag(boolean value) -> value;
            case Many(List<TraceValue> values) -> {
                // List.of and toList of a stream cannot be used: a value without a type is a null.
                List<Object> items = new ArrayList<>(values.size());
                values.forEach(value -> items.add(value.json()));
                yield items;
            }
            default -> text();
        };
    }

    /** Tells the value apart from every other value, whatever its type. Series are ordered by it, so its form is fixed. */
    default String key() {
        return switch (this) {
            case Missing _ -> "a" + text();
            case Text _ -> "b" + text();
            case Int _ -> "c" + text();
            case Decimal _ -> "d" + text();
            case Flag _ -> "e" + text();
            case Elapsed _ -> "f" + text();
            case Status _ -> "g" + text();
            case Kind _ -> "h" + text();
            case Many(List<TraceValue> values) -> {
                StringBuilder key = new StringBuilder("i");
                for (TraceValue value : values) {
                    String item = value.key();
                    key.append(ByteText.utf8Length(item)).append(':').append(item);
                }
                yield key.toString();
            }
        };
    }
}
