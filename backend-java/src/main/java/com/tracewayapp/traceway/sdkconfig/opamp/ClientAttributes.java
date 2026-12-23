package com.tracewayapp.traceway.sdkconfig.opamp;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.util.GoFloat;
import com.tracewayapp.traceway.util.GoStrings;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Flattens an agent description into the attributes rules match on. */
final class ClientAttributes {
    static final int MAX_ATTRIBUTES = 128;
    static final int MAX_VALUE_BYTES = 1024;
    private static final int MAX_KEY_BYTES = 128;

    private ClientAttributes() {}

    /**
     * Identifying attributes come first and win over others of the same key, which only fill what is left of the limit, so
     * a client cannot crowd out its own {@code service.instance.id}.
     */
    static Map<String, String> of(AgentPoll.Description description) {
        Map<String, String> attributes = new HashMap<>();
        add(attributes, description.identifying(), Set.of());
        add(attributes, description.other(), Set.copyOf(attributes.keySet()));
        return attributes;
    }

    private static void add(Map<String, String> attributes, List<KeyValue> more, Set<String> kept) {
        for (KeyValue attribute : more) {
            String key = attribute.getKey();
            if (kept.contains(key) || key.isEmpty() || GoStrings.utf8Length(key) > MAX_KEY_BYTES
                    || (attributes.size() >= MAX_ATTRIBUTES && !attributes.containsKey(key))) {
                continue;
            }
            String value = text(attribute.getValue());
            if (value != null) {
                attributes.put(key, value);
            }
        }
    }

    /** The value as text, or null when it has none or is over the limit. */
    private static String text(AnyValue value) {
        if (value.hasArrayValue()) {
            return arrayText(value.getArrayValue().getValuesList());
        }
        String text = scalarText(value);
        return text == null || GoStrings.utf8Length(text) > MAX_VALUE_BYTES ? null : text;
    }

    private static String scalarText(AnyValue value) {
        return switch (value.getValueCase()) {
            case STRING_VALUE -> value.getStringValue();
            case BOOL_VALUE -> Boolean.toString(value.getBoolValue());
            case INT_VALUE -> Long.toString(value.getIntValue());
            case DOUBLE_VALUE -> GoFloat.formatG(value.getDoubleValue());
            default -> null;
        };
    }

    /**
     * An array is matched as the JSON text of its scalar items. Nested arrays are left out and the text stops at the limit:
     * encoding them as strings doubles the escaping at every level, so a poll of a few hundred bytes could build gigabytes.
     */
    private static String arrayText(List<AnyValue> items) {
        StringBuilder out = new StringBuilder("[");
        int size = 1;
        for (AnyValue item : items) {
            String text = scalarText(item);
            if (text == null) {
                continue;
            }
            if (size + GoStrings.utf8Length(text) + 3 > MAX_VALUE_BYTES) {
                return null;
            }
            String encoded = (size > 1 ? "," : "") + GoJson.encodeString(text);
            out.append(encoded);
            size += GoStrings.utf8Length(encoded);
            if (size + 1 > MAX_VALUE_BYTES) {
                return null;
            }
        }
        return out.append(']').toString();
    }
}
