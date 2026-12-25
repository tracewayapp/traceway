package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.util.FloatText;
import com.tracewayapp.traceway.util.Strings;
import java.util.List;
import java.util.Map;

/** Targets a rule at clients by an attribute of their OpAMP agent description. An empty attribute counts as absent. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Condition(String key, String op, Object value, @OmitEmpty List<Object> values) {
    public static Condition equalTo(String key, String value) {
        return new Condition(key, "eq", value, null);
    }

    boolean isNumeric() {
        return switch (op) {
            case "gt", "gte", "lt", "lte" -> true;
            default -> false;
        };
    }

    /** The dashboard form sends "120": stored as the number, the document and its hash do not depend on how it was typed. */
    Condition canonical() {
        Double number = isNumeric() ? numberOf(value) : null;
        return number == null ? this : new Condition(key, op, number, values);
    }

    boolean matches(Map<String, String> attributes) {
        String actual = attributes.getOrDefault(key, "");
        boolean present = !actual.isEmpty();
        return switch (op) {
            case "exists" -> present;
            case "not_exists" -> !present;
            case "eq" -> present && isSame(actual, value);
            case "neq" -> !present || !isSame(actual, value);
            case "in" -> present && isAny(actual);
            case "not_in" -> !present || !isAny(actual);
            case "contains" -> present && actual.contains(text(value));
            case "icontains" -> present && Strings.toLower(actual).contains(Strings.toLower(text(value)));
            case "starts_with" -> present && actual.startsWith(text(value));
            case "glob" -> present && Glob.matches(actual, text(value));
            case "version" -> present && Versions.satisfies(actual, text(value));
            case "gt", "gte", "lt", "lte" -> present && compares(FloatText.tryParse(Strings.trimSpace(actual)), numberOf(value));
            default -> false;
        };
    }

    private boolean compares(Double actual, Double expected) {
        if (actual == null || expected == null) {
            return false;
        }
        double a = actual;
        double e = expected;
        return switch (op) {
            case "gt" -> a > e;
            case "gte" -> a >= e;
            case "lt" -> a < e;
            default -> a <= e;
        };
    }

    private boolean isAny(String actual) {
        return values != null && values.stream().anyMatch(expected -> isSame(actual, expected));
    }

    private static boolean isSame(String actual, Object expected) {
        if (expected instanceof Double number) {
            Double parsed = FloatText.tryParse(Strings.trimSpace(actual));
            if (parsed != null) {
                return parsed.doubleValue() == number;
            }
        }
        return actual.equals(text(expected));
    }

    private static String text(Object scalar) {
        return switch (scalar) {
            case null -> "";
            case Double number -> FloatText.f(number);
            default -> scalar.toString();
        };
    }

    /** The expected side of a numeric comparison: a number, or text holding a finite one. Null for anything else. */
    static Double numberOf(Object value) {
        return switch (value) {
            case Double number -> number;
            case String text -> {
                Double parsed = FloatText.tryParse(Strings.trimSpace(text));
                yield parsed == null || parsed.isInfinite() || parsed.isNaN() ? null : parsed;
            }
            case null, default -> null;
        };
    }
}
