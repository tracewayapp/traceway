package com.tracewayapp.traceway.mcp.schema;

import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.mcp.json.GoInt;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.mcp.json.RecordShape;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The JSON Schema of a tool's input or output, derived from its record as Go's {@code jsonschema.For} derives it from
 * the struct, and written with the keywords in the same order.
 *
 * @param types      empty for a value of any type
 * @param properties null unless this is an object of known fields, which allows no others
 * @param additional the values of a map
 */
public record Schema(List<String> types, String description, Map<String, Schema> properties, List<String> required,
        Schema items, Schema additional, Long minimum, Long maximum) {

    /** A result passed through from the API: always an object, whose shape the API owns. */
    public static final Schema PASS_THROUGH = scalar("object");

    private static final Schema ANY = new Schema(List.of(), "", null, List.of(), null, null, null, null);
    private static final Map<Class<?>, Schema> INPUTS = new ConcurrentHashMap<>();
    private static final Map<Class<?>, Schema> OUTPUTS = new ConcurrentHashMap<>();

    public static Schema ofInput(Class<?> type) {
        return INPUTS.computeIfAbsent(type, t -> new Derivation(false).record(t));
    }

    /** Like an input's, except that any map may be null, as a nil Go map is written. */
    public static Schema ofOutput(Class<?> type) {
        return OUTPUTS.computeIfAbsent(type, t -> new Derivation(true).record(t));
    }

    private static Schema scalar(String type) {
        return new Schema(List.of(type), "", null, List.of(), null, null, null, null);
    }

    private Schema orNull() {
        return types.isEmpty() || types.contains("null") ? this
                : new Schema(List.of("null", types.getFirst()), description, properties, required, items, additional, minimum, maximum);
    }

    private Schema describedAs(String text) {
        return text.isEmpty() ? this : new Schema(types, text, properties, required, items, additional, minimum, maximum);
    }

    private record Derivation(boolean nullMaps) {

        Schema record(Class<?> type) {
            Map<String, Schema> properties = new LinkedHashMap<>();
            List<RecordShape.Field> fields = RecordShape.of(type).fields();
            for (RecordShape.Field field : fields) {
                Schema schema = of(field.type(), field.width());
                properties.put(field.name(), (field.nullable() ? schema.orNull() : schema).describedAs(field.description()));
            }
            List<String> required = fields.stream().filter(RecordShape.Field::required).map(RecordShape.Field::name).toList();
            return new Schema(List.of("object"), "", properties, required, null, null, null, null);
        }

        private Schema of(Type type, GoInt.Width width) {
            if (type instanceof ParameterizedType generic) {
                Type[] arguments = generic.getActualTypeArguments();
                Schema element = of(arguments[arguments.length - 1], GoInt.Width.INT);
                return generic.getRawType() == List.class
                        ? new Schema(List.of("null", "array"), "", null, List.of(), element, null, null, null)
                        : new Schema(nullMaps ? List.of("null", "object") : List.of("object"), "", null, List.of(), null, element, null, null);
            }
            if (type == long.class || type == Long.class) {
                return new Schema(List.of("integer"), "", null, List.of(), null, null, width.minimum, width.maximum);
            }
            if (type == double.class || type == Double.class) {
                return scalar("number");
            }
            if (type == boolean.class || type == Boolean.class) {
                return scalar("boolean");
            }
            if (type == String.class || type == UUID.class || type == OffsetDateTime.class) {
                return scalar("string");
            }
            return type == Object.class || type == RawJson.class ? ANY : record((Class<?>) type);
        }
    }

    @JsonValue
    JsonNode json() {
        if (types.isEmpty() && description.isEmpty()) {
            return BooleanNode.TRUE;
        }
        ObjectNode out = GoJson.object();
        if (types.size() == 1) {
            out.put("type", types.getFirst());
        } else if (!types.isEmpty()) {
            array(out.putArray("type"), types);
        }
        if (properties != null && !properties.isEmpty()) {
            ObjectNode fields = out.putObject("properties");
            properties.forEach((name, schema) -> fields.set(name, schema.json()));
        }
        if (items != null) {
            out.set("items", items.json());
        }
        if (!description.isEmpty()) {
            out.put("description", description);
        }
        if (minimum != null) {
            out.put("minimum", minimum);
        }
        if (maximum != null) {
            out.put("maximum", maximum);
        }
        if (!required.isEmpty()) {
            array(out.putArray("required"), required);
        }
        if (properties != null) {
            out.put("additionalProperties", false);
        } else if (additional != null) {
            out.set("additionalProperties", additional.json());
        }
        return out;
    }

    private static void array(ArrayNode out, List<String> values) {
        values.forEach(out::add);
    }
}
