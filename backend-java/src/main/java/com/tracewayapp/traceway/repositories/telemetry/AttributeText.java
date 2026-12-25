package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.json.ComparedJson;
import com.tracewayapp.traceway.util.FloatText;
import com.tracewayapp.traceway.util.Uuids;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** How attributes and lists are written into the readable columns. */
public final class AttributeText {
    public static final String SESSION_ID = "session.id";
    /** Only steers symbolication at ingest: the lossless OTLP payload keeps it, no readable column does. */
    public static final String DEBUG_IDS = "traceway.debug_ids";

    private AttributeText() {}

    /**
     * Spells a session id the way session reads look it up, lowercase and dashed, whatever form the SDK sent. Anything
     * that is not a UUID is kept as sent.
     */
    public static String canonicalSessionId(String value) {
        UUID id = Uuids.parse(value);
        return id == null ? value : id.toString();
    }

    /** Prepares a readable attribute map for storage, in place. */
    public static void normalize(Map<String, String> attributes) {
        attributes.remove(DEBUG_IDS);
        attributes.computeIfPresent(SESSION_ID, (key, value) -> canonicalSessionId(value));
    }

    /** Keys verbatim, strings as text, everything else as JSON. The exact types stay in the lossless payload. */
    public static Map<String, String> strings(List<KeyValue> attributes) {
        Map<String, String> result = new TreeMap<>();
        for (KeyValue attribute : attributes) {
            if (attribute.getKey().equals("exception.stacktrace")) {
                continue;
            }
            switch (value(attribute.getValue())) {
                case null -> { }
                case String text -> result.put(attribute.getKey(), text);
                case Object other -> result.put(attribute.getKey(), ComparedJson.text(other));
            }
        }
        normalize(result);
        return result;
    }

    /** Typed values for a JSON column, normalized like {@link #strings}. */
    public static Map<String, Object> typed(List<KeyValue> attributes) {
        Map<String, Object> result = typedRaw(attributes);
        result.remove(DEBUG_IDS);
        if (result.get(SESSION_ID) instanceof String id) {
            result.put(SESSION_ID, canonicalSessionId(id));
        }
        return result;
    }

    private static Map<String, Object> typedRaw(List<KeyValue> attributes) {
        Map<String, Object> result = new TreeMap<>();
        for (KeyValue attribute : attributes) {
            result.put(attribute.getKey(), value(attribute.getValue()));
        }
        return result;
    }

    /** What {@code encoding/json} would write for the value: arrays as lists, key/value lists as sorted maps; null without one. */
    public static Object value(AnyValue value) {
        return switch (value.getValueCase()) {
            case STRING_VALUE -> value.getStringValue();
            case INT_VALUE -> value.getIntValue();
            case BOOL_VALUE -> value.getBoolValue();
            case DOUBLE_VALUE -> {
                double number = value.getDoubleValue();
                yield Double.isFinite(number) ? (Object) number : FloatText.g(number);
            }
            case BYTES_VALUE -> Base64.getEncoder().encodeToString(value.getBytesValue().toByteArray());
            case ARRAY_VALUE -> {
                List<Object> values = new ArrayList<>(value.getArrayValue().getValuesCount());
                value.getArrayValue().getValuesList().forEach(item -> values.add(value(item)));
                yield values;
            }
            case KVLIST_VALUE -> typedRaw(value.getKvlistValue().getValuesList());
            default -> null;
        };
    }

    /** Sorted JSON, {@code {}} for none. */
    public static String json(Map<String, String> attributes) {
        return attributes == null || attributes.isEmpty() ? "{}" : ComparedJson.text(attributes);
    }

    public static String csv(List<String> values) {
        return values == null ? "" : String.join(",", values);
    }
}
