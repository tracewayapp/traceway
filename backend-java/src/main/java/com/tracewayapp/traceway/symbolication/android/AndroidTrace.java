package com.tracewayapp.traceway.symbolication.android;

import com.tracewayapp.traceway.util.GoStrings;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Gives the frames of a Java or Kotlin stack trace the names and lines they had before R8 or ProGuard. */
public final class AndroidTrace {
    private static final int MAX_FRAMES = 50;

    private final R8Artifact mapping;
    private final StringBuilder out = new StringBuilder();
    private int frames;

    private AndroidTrace(R8Artifact mapping) {
        this.mapping = mapping;
    }

    /** {@code <indent>at <reference>(<location>)} */
    private record Line(String indent, String reference, String location) {
        private static final Pattern NUMBER = Pattern.compile(":([+-]?[0-9]+)\\z");

        static Optional<Line> parse(String line) {
            int start = skipSpace(line, 0);
            int reference = skipSpace(line, Math.min(line.length(), start + 2));
            int end = line.length();
            while (end > reference && R8Mapping.isSpace(line.charAt(end - 1))) {
                end--;
            }
            if (!line.startsWith("at", start) || reference == start + 2 || end <= reference
                    || line.charAt(end - 1) != ')') {
                return Optional.empty();
            }
            int location = line.lastIndexOf('(', end - 2);
            return location <= reference ? Optional.empty() : Optional.of(new Line(line.substring(0, start),
                    line.substring(reference, location), line.substring(location + 1, end - 1)));
        }

        private static int skipSpace(String line, int from) {
            int at = from;
            while (at < line.length() && R8Mapping.isSpace(line.charAt(at))) {
                at++;
            }
            return at;
        }

        /** 0 when the location has none; a number that is too large counts as the largest one. */
        long lineNumber() {
            Matcher number = NUMBER.matcher(location);
            if (!number.find()) {
                return 0;
            }
            try {
                return Long.parseLong(number.group(1));
            } catch (NumberFormatException e) {
                return number.group(1).startsWith("-") ? Long.MIN_VALUE : Long.MAX_VALUE;
            }
        }
    }

    /** Whether the text has at least one frame. */
    public static boolean isOne(String text) {
        return Arrays.stream(text.split("\n", -1)).anyMatch(line -> Line.parse(line).isPresent());
    }

    /** @param mapping an artifact of {@link R8Artifact} */
    public static String retrace(ByteBuffer mapping, String text) {
        R8Artifact opened = R8Artifact.open(mapping).orElse(null);
        if (opened == null) {
            return text;
        }
        AndroidTrace trace = new AndroidTrace(opened);
        for (String line : GoStrings.trimRight(text, '\n').split("\n", -1)) {
            Line frame = trace.frames < MAX_FRAMES ? Line.parse(line).orElse(null) : null;
            if (frame == null || !trace.add(frame)) {
                trace.addWithClassNames(line);
            }
        }
        return trace.out.toString();
    }

    /** @return false when the class of the frame was not renamed */
    private boolean add(Line line) {
        int dot = line.reference.lastIndexOf('.');
        R8Artifact.ClassName owner = dot < 0 ? null : mapping.find(line.reference.substring(0, dot)).orElse(null);
        if (owner == null) {
            return false;
        }
        String method = line.reference.substring(dot + 1);
        long number = line.lineNumber();
        List<R8Artifact.Original> resolved = mapping.originals(owner, method, number);
        for (R8Artifact.Original origin : resolved) {
            add(line.indent, origin.function(), origin.file() + ":" + origin.line());
        }
        if (resolved.isEmpty()) {
            add(line.indent, owner.original() + "." + method, owner.file() + (number > 0 ? ":" + number : ""));
        }
        return true;
    }

    private void add(String indent, String function, String location) {
        out.append(indent).append("at ").append(function).append('(').append(location).append(")\n");
        frames++;
    }

    /** Copies a line and gives every class in it its original name. */
    private void addWithClassNames(String line) {
        int at = 0;
        while (at < line.length()) {
            if (!startsName(line, at)) {
                out.append(line.charAt(at++));
                continue;
            }
            int start = at++;
            while (at < line.length()) {
                char c = line.charAt(at);
                if (startsName(line, at) || c >= '0' && c <= '9') {
                    at++;
                } else if (c == '.' && startsName(line, at + 1)) {
                    at += 2;
                } else {
                    break;
                }
            }
            String name = line.substring(start, at);
            out.append(mapping.find(name).map(R8Artifact.ClassName::original).orElse(name));
        }
        out.append('\n');
    }

    private static boolean startsName(String line, int at) {
        if (at >= line.length()) {
            return false;
        }
        char c = line.charAt(at);
        return c == '_' || c == '$' || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z';
    }
}
