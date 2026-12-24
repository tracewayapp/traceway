package com.tracewayapp.traceway.mcp.text;


import com.tracewayapp.traceway.util.GoQuote;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** The arguments of a translated call, written in the order the CLI invocation gave them. */
final class ToolCall {
    private static final Pattern NUMBER = Pattern.compile("-?[0-9]+(\\.[0-9]+)?");

    private sealed interface Argument {}

    private record Scalar(String text) implements Argument {}

    private record Items(List<String> texts) implements Argument {}

    private record Entries(List<String> texts) implements Argument {}

    private final Map<String, Argument> arguments = new LinkedHashMap<>();

    void set(String name, String text) {
        arguments.put(name, new Scalar(text));
    }

    void append(String name, String text) {
        if (!(arguments.computeIfAbsent(name, _ -> new Items(new ArrayList<>())) instanceof Items items)) {
            throw new IllegalStateException(name + " is both a value and a list");
        }
        items.texts.add(text);
    }

    void entry(String name, String key, String text) {
        if (!(arguments.computeIfAbsent(name, _ -> new Entries(new ArrayList<>())) instanceof Entries entries)) {
            throw new IllegalStateException(name + " is both a value and a map");
        }
        entries.texts.add(string(key) + ": " + text);
    }

    boolean isEmpty() {
        return arguments.isEmpty();
    }

    /** {@code {"hash": "<hash>"}}, or nothing without arguments. */
    String render() {
        if (arguments.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        arguments.forEach((name, argument) -> parts.add(string(name) + ": " + switch (argument) {
            case Scalar scalar -> scalar.text;
            case Items items -> "[" + String.join(", ", items.texts) + "]";
            case Entries entries -> "{" + String.join(", ", entries.texts) + "}";
        }));
        return "{" + String.join(", ", parts) + "}";
    }

    /** A shell word as JSON: numbers and booleans bare, anything else quoted. */
    static String value(String word) {
        return NUMBER.matcher(word).matches() || word.equals("true") || word.equals("false") ? word : string(word);
    }

    static String string(String text) {
        return GoQuote.quote(text);
    }
}
