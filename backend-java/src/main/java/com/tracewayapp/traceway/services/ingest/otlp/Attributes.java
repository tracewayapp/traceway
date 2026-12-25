package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.json.ComparedJson;
import com.tracewayapp.traceway.util.FloatText;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.AnyValue.ValueCase;
import io.opentelemetry.proto.common.v1.KeyValue;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.function.Function;

/** Reads OTLP attribute lists. A lookup takes the first attribute with the key and a value of the wanted type. */
final class Attributes {
    private Attributes() {}

    /** The scalar attributes as text; lists, maps and bytes are left out. Null when the sender sent none at all. */
    static Map<String, String> scalars(List<KeyValue> attributes) {
        if (attributes.isEmpty()) {
            return null;
        }
        Map<String, String> result = HashMap.newHashMap(attributes.size());
        for (KeyValue attribute : attributes) {
            switch (attribute.getValue().getValueCase()) {
                case STRING_VALUE, INT_VALUE, DOUBLE_VALUE, BOOL_VALUE ->
                        result.put(attribute.getKey(), text(attribute.getValue()));
                default -> { }
            }
        }
        return result;
    }

    private static AnyValue find(List<KeyValue> attributes, String key, ValueCase type) {
        for (KeyValue attribute : attributes) {
            if (attribute.getValue().getValueCase() == type && attribute.getKey().equals(key)) {
                return attribute.getValue();
            }
        }
        return null;
    }

    static String string(List<KeyValue> attributes, String key) {
        AnyValue value = find(attributes, key, ValueCase.STRING_VALUE);
        return value == null ? "" : value.getStringValue();
    }

    /** The first non-empty string any of the lists has for the key. */
    @SafeVarargs
    static String firstString(String key, List<KeyValue>... sets) {
        for (List<KeyValue> attributes : sets) {
            String value = string(attributes, key);
            if (!value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    static OptionalLong integer(List<KeyValue> attributes, String key) {
        AnyValue value = find(attributes, key, ValueCase.INT_VALUE);
        return value == null ? OptionalLong.empty() : OptionalLong.of(value.getIntValue());
    }

    static boolean isTrue(List<KeyValue> attributes, String key) {
        AnyValue value = find(attributes, key, ValueCase.BOOL_VALUE);
        return value != null && value.getBoolValue();
    }

    /** Every non-empty string under the key, sent as a scalar or, as captured headers are, as a list. */
    static List<String> strings(List<KeyValue> attributes, String key) {
        List<String> result = new ArrayList<>();
        for (KeyValue attribute : attributes) {
            if (!attribute.getKey().equals(key)) {
                continue;
            }
            List<AnyValue> values = attribute.getValue().hasArrayValue()
                    ? attribute.getValue().getArrayValue().getValuesList() : List.of(attribute.getValue());
            values.stream().map(AnyValue::getStringValue).filter(text -> !text.isEmpty()).forEach(result::add);
        }
        return result;
    }

    /** The items of a list attribute, "" for one that is not a string. */
    static List<String> stringList(List<KeyValue> attributes, String key) {
        return list(attributes, key, AnyValue::getStringValue);
    }

    /** The items of a list attribute, 0 for one that is not a number. */
    static List<Long> integerList(List<KeyValue> attributes, String key) {
        return list(attributes, key, item -> item.hasDoubleValue() ? (long) item.getDoubleValue() : item.getIntValue());
    }

    private static <T> List<T> list(List<KeyValue> attributes, String key, Function<AnyValue, T> read) {
        AnyValue value = find(attributes, key, ValueCase.ARRAY_VALUE);
        return value == null ? List.of() : value.getArrayValue().getValuesList().stream().map(read).toList();
    }

    /** Any value as text: scalars as they read, lists and maps as JSON. */
    static String text(AnyValue value) {
        return switch (value.getValueCase()) {
            case STRING_VALUE -> value.getStringValue();
            case INT_VALUE -> Long.toString(value.getIntValue());
            case DOUBLE_VALUE -> FloatText.g(value.getDoubleValue());
            case BOOL_VALUE -> Boolean.toString(value.getBoolValue());
            case BYTES_VALUE -> value.getBytesValue().toStringUtf8();
            case ARRAY_VALUE, KVLIST_VALUE -> {
                try {
                    yield ComparedJson.text(json(value));
                } catch (RuntimeException e) {
                    // JSON has no NaN or infinity.
                    yield "";
                }
            }
            default -> "";
        };
    }

    private static Object json(AnyValue value) {
        return switch (value.getValueCase()) {
            case STRING_VALUE -> value.getStringValue();
            case INT_VALUE -> value.getIntValue();
            case DOUBLE_VALUE -> value.getDoubleValue();
            case BOOL_VALUE -> value.getBoolValue();
            case BYTES_VALUE -> value.getBytesValue().toByteArray();
            case ARRAY_VALUE -> {
                List<Object> items = new ArrayList<>();
                value.getArrayValue().getValuesList().forEach(item -> items.add(json(item)));
                yield items;
            }
            case KVLIST_VALUE -> {
                Map<String, Object> fields = new TreeMap<>();
                value.getKvlistValue().getValuesList().forEach(field -> fields.put(field.getKey(), json(field.getValue())));
                yield fields;
            }
            default -> null;
        };
    }
}
