package com.tracewayapp.traceway.json;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.StreamSupport;

/** JSON decoded into Go's {@code any}: every number is a float64 and every object a map, which encodes with sorted keys. */
public final class GoAny {
    private GoAny() {}

    public static Object of(JsonNode node) {
        return switch (node.getNodeType()) {
            case NULL, MISSING -> null;
            case BOOLEAN -> node.booleanValue();
            case NUMBER -> node.doubleValue();
            case ARRAY -> StreamSupport.stream(node.spliterator(), false).map(GoAny::of).toList();
            case OBJECT -> object(node);
            default -> node.asText();
        };
    }

    private static Map<String, Object> object(JsonNode node) {
        Map<String, Object> values = new TreeMap<>();
        node.properties().forEach(field -> values.put(field.getKey(), of(field.getValue())));
        return values;
    }

    /** {@code json.Unmarshal} into a {@code map[string]any}, null for text that is not a JSON object. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(String json) {
        JsonNode node = RawJson.treeOrNull(new RawJson(json));
        return node != null && node.isObject() ? (Map<String, Object>) of(node) : null;
    }
}
