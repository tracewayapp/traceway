package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.util.FloatText;
import java.util.List;
import java.util.stream.Collectors;

/** A condition (key, op, value or values) or exactly one of event, all, any and not. */
@HeldByPointer
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Matcher(
        BrowserEventMatcher event,
        @OmitEmpty String key,
        @OmitEmpty String op,
        Object value,
        @OmitEmpty List<Object> values,
        @OmitEmpty List<Matcher> all,
        @OmitEmpty List<Matcher> any,
        Matcher not) {
    /** What the chip of a session's recording reason calls this. */
    public String label() {
        if (event != null) {
            return event.type() + "(" + event.value() + ")";
        }
        if (!key.isEmpty()) {
            if (key.equals("event.name") && op.equals("eq") && value != null) {
                return text(value);
            }
            String condition = key + " " + op;
            if (value != null) {
                return condition + " " + text(value);
            }
            return isEmpty(values) ? condition
                    : condition + values.stream().map(Matcher::text).collect(Collectors.joining(" ", " [", "]"));
        }
        if (not != null) {
            return "not " + not.label();
        }
        return isEmpty(any) ? joined(all, " and ") : joined(any, " or ");
    }

    private static String joined(List<Matcher> parts, String between) {
        return parts.stream().map(Matcher::label).collect(Collectors.joining(between, "(", ")"));
    }

    private static boolean isEmpty(List<?> list) {
        return list == null || list.isEmpty();
    }

    /** {@code fmt.Sprint} of a string, a number or a bool. */
    private static String text(Object value) {
        return value instanceof Double number ? FloatText.g(number) : value.toString();
    }
}
