package com.tracewayapp.traceway.queries.logquery;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A Loki pattern expression: literal text and {@code <name>} or {@code <_>} captures. */
final class LinePattern {
    /** @param name of a capture, null for literal text */
    private record Part(String literal, String name) {
        boolean isCapture() {
            return name != null;
        }
    }

    private static final String UNNAMED = "_";

    private final List<Part> parts;

    private LinePattern(List<Part> parts) {
        this.parts = parts;
    }

    /** Throws {@link IllegalArgumentException} with what is wrong. */
    static LinePattern parse(String text) {
        List<Part> parts = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int literal = 0;
        int i = 0;
        while (i < text.length()) {
            int end = text.charAt(i) == '<' ? text.indexOf('>', i) : -1;
            String name = end > i + 1 ? text.substring(i + 1, end) : "";
            if (!LogqlParser.isLabelName(name)) {
                i++;
                continue;
            }
            if (i > literal) {
                parts.add(new Part(text.substring(literal, i), null));
            }
            if (!parts.isEmpty() && parts.getLast().isCapture()) {
                throw new IllegalArgumentException("two captures must be separated by literal text");
            }
            if (!name.equals(UNNAMED) && !seen.add(name)) {
                throw new IllegalArgumentException("the capture <" + name + "> appears twice");
            }
            parts.add(new Part(null, name));
            i = end + 1;
            literal = i;
        }
        if (literal < text.length()) {
            parts.add(new Part(text.substring(literal), null));
        }
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("the pattern is empty");
        }
        return new LinePattern(parts);
    }

    boolean hasNames() {
        return parts.stream().anyMatch(part -> part.isCapture() && !part.name.equals(UNNAMED));
    }

    /**
     * Extracts as Loki's pattern parser does: a leading literal must start the line, each capture runs to the next literal,
     * and a literal that is missing ends the match with the capture before it taking the rest.
     */
    void extract(String line, LineLabels labels) {
        int next = 0;
        int at = 0;
        if (!parts.getFirst().isCapture()) {
            if (!line.startsWith(parts.getFirst().literal)) {
                return;
            }
            at = parts.getFirst().literal.length();
            next = 1;
        }
        for (; next < parts.size(); next += 2) {
            String literal = next + 1 < parts.size() ? parts.get(next + 1).literal : null;
            int end = literal == null ? -1 : line.indexOf(literal, at);
            if (!parts.get(next).name.equals(UNNAMED)) {
                labels.extract(parts.get(next).name, line.substring(at, end < 0 ? line.length() : end));
            }
            if (end < 0) {
                return;
            }
            at = end + literal.length();
        }
    }

    /** Whether the whole line fits, for the {@code |>} filter. */
    boolean matches(String line) {
        int next = 0;
        int at = 0;
        if (!parts.getFirst().isCapture()) {
            if (!line.startsWith(parts.getFirst().literal)) {
                return false;
            }
            at = parts.getFirst().literal.length();
            next = 1;
        }
        for (; next < parts.size(); next += 2) {
            if (next + 1 == parts.size()) {
                return true;
            }
            String literal = parts.get(next + 1).literal;
            if (next + 2 == parts.size()) {
                return line.length() - at >= literal.length() && line.endsWith(literal);
            }
            int end = line.indexOf(literal, at);
            if (end < 0) {
                return false;
            }
            at = end + literal.length();
        }
        return at == line.length();
    }
}
