package com.tracewayapp.traceway.mcp.schema;

import com.tracewayapp.traceway.mcp.json.JsonNumber;

import com.tracewayapp.traceway.util.GoQuote;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Checks a tool's arguments against its schema with the messages of Go's {@code jsonschema}, which the model reads to
 * correct its call. Where Go picks one of several problems at random, this picks the first in alphabetical order.
 */
public final class SchemaValidator {
    private static final BigInteger UINT64_LIMIT = BigInteger.ONE.shiftLeft(64);

    private SchemaValidator() {}

    /** The problem with the arguments, or null. */
    public static String problem(Schema schema, Map<String, Object> arguments) {
        String unreadable = unrepresentable(arguments);
        if (unreadable != null) {
            return "number " + unreadable + " cannot be represented as a float64";
        }
        return check(schema, arguments, "", "root");
    }

    private static String unrepresentable(Object value) {
        return switch (value) {
            case JsonNumber number -> Double.isInfinite(number.value()) ? number.literal() : null;
            case Map<?, ?> object -> new TreeMap<>(object).values().stream()
                    .map(SchemaValidator::unrepresentable).filter(n -> n != null).findFirst().orElse(null);
            case List<?> array -> array.stream()
                    .map(SchemaValidator::unrepresentable).filter(n -> n != null).findFirst().orElse(null);
            case null, default -> null;
        };
    }

    private static String check(Schema schema, Object value, String path, String name) {
        String problem = problem(schema, value, path);
        return problem == null ? null : "validating " + name + ": " + problem;
    }

    private static String checkAt(Schema schema, Object value, String path) {
        return check(schema, value, path, path);
    }

    private static String problem(Schema schema, Object value, String path) {
        String type = typeOf(value);
        if (!schema.types().isEmpty() && !schema.types().contains(type)
                && !(type.equals("integer") && schema.types().contains("number"))) {
            return "type: " + (value == null ? "<invalid reflect.Value>" : display(value)) + " has type " + GoQuote.quote(type) + ", want "
                    + (schema.types().size() == 1 ? "" : "one of ") + GoQuote.quote(String.join(", ", schema.types()));
        }
        return switch (value) {
            case JsonNumber number -> outOfBounds(schema, number);
            case List<?> array when schema.items() != null -> array.stream()
                    .map(item -> checkAt(schema.items(), item, path + "/items")).filter(p -> p != null).findFirst().orElse(null);
            case Map<?, ?> object -> objectProblem(schema, object, path);
            case null, default -> null;
        };
    }

    private static String outOfBounds(Schema schema, JsonNumber number) {
        if (schema.minimum() == null && schema.maximum() == null) {
            return null;
        }
        BigDecimal value = exact(number);
        if (schema.minimum() != null && value.compareTo(BigDecimal.valueOf(schema.minimum())) < 0) {
            return "minimum: " + fraction(value) + " is less than " + schema.minimum() + ".000000";
        }
        if (schema.maximum() != null && value.compareTo(BigDecimal.valueOf(schema.maximum())) > 0) {
            return "maximum: " + fraction(value) + " is greater than " + schema.maximum() + ".000000";
        }
        return null;
    }

    private static String objectProblem(Schema schema, Map<?, ?> object, String path) {
        Map<String, Object> sorted = new TreeMap<>();
        object.forEach((key, value) -> sorted.put((String) key, value));
        if (schema.properties() == null) {
            return schema.additional() == null ? null : sorted.values().stream()
                    .map(value -> checkAt(schema.additional(), value, path + "/additionalProperties"))
                    .filter(p -> p != null).findFirst().orElse(null);
        }
        for (Map.Entry<String, Object> entry : sorted.entrySet()) {
            Schema property = schema.properties().get(entry.getKey());
            String problem = property == null ? null : checkAt(property, entry.getValue(), path + "/properties/" + entry.getKey());
            if (problem != null) {
                return problem;
            }
        }
        List<String> unexpected = sorted.keySet().stream().filter(key -> !schema.properties().containsKey(key)).toList();
        if (!unexpected.isEmpty()) {
            return "unexpected additional properties " + quoted(unexpected);
        }
        List<String> missing = schema.required().stream().filter(key -> !sorted.containsKey(key)).toList();
        return missing.isEmpty() ? null : "required: missing properties: " + quoted(missing);
    }

    private static String quoted(List<String> names) {
        return names.stream().map(GoQuote::quote).collect(Collectors.joining(" ", "[", "]"));
    }

    private static String typeOf(Object value) {
        return switch (value) {
            case null -> "null";
            case Boolean _ -> "boolean";
            case String _ -> "string";
            case List<?> _ -> "array";
            case Map<?, ?> _ -> "object";
            case JsonNumber number -> number.value() % 1 == 0 ? "integer" : "number";
            default -> throw new IllegalArgumentException("not a JSON value: " + value.getClass());
        };
    }

    /** Go's {@code %v} of the decoded value. */
    private static String display(Object value) {
        return switch (value) {
            case null -> "<nil>";
            case JsonNumber number -> displayNumber(number);
            case List<?> array -> array.stream().map(SchemaValidator::display).collect(Collectors.joining(" ", "[", "]"));
            case Map<?, ?> object -> new TreeMap<>(object).entrySet().stream()
                    .map(e -> e.getKey() + ":" + display(e.getValue())).collect(Collectors.joining(" ", "map[", "]"));
            default -> value.toString();
        };
    }

    private static BigInteger integer(JsonNumber number) {
        if (number.literal().chars().anyMatch(c -> c == '.' || c == 'e' || c == 'E')) {
            return null;
        }
        BigInteger value = new BigInteger(number.literal());
        return value.bitLength() < 64 || value.signum() > 0 && value.compareTo(UINT64_LIMIT) < 0 ? value : null;
    }

    private static BigDecimal exact(JsonNumber number) {
        BigInteger integer = integer(number);
        return integer != null ? new BigDecimal(integer) : new BigDecimal(number.value());
    }

    private static String displayNumber(JsonNumber number) {
        BigInteger integer = integer(number);
        if (integer != null) {
            return integer.toString();
        }
        double value = number.value();
        double size = Math.abs(value);
        BigDecimal shortest = new BigDecimal(Double.toString(value)).stripTrailingZeros();
        if (size == 0) {
            return number.literal().startsWith("-") ? "-0" : "0";
        }
        if (size >= 1e-4 && size < 1e21) {
            return shortest.toPlainString();
        }
        String digits = shortest.unscaledValue().abs().toString();
        int exponent = digits.length() - 1 - shortest.scale();
        return (value < 0 ? "-" : "") + digits.charAt(0) + (digits.length() > 1 ? "." + digits.substring(1) : "")
                + "e" + (exponent < 0 ? "-" : "+") + (Math.abs(exponent) < 10 ? "0" : "") + Math.abs(exponent);
    }

    /** Go's {@code big.Rat}: a fraction in lowest terms. */
    private static String fraction(BigDecimal value) {
        BigInteger numerator = value.scale() > 0 ? value.unscaledValue() : value.toBigIntegerExact();
        BigInteger denominator = value.scale() > 0 ? BigInteger.TEN.pow(value.scale()) : BigInteger.ONE;
        BigInteger common = numerator.gcd(denominator);
        return numerator.divide(common) + "/" + denominator.divide(common);
    }
}
