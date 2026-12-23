package com.tracewayapp.traceway.symbolication.android;

import com.tracewayapp.traceway.symbolication.android.R8Mapping.Lines;
import com.tracewayapp.traceway.symbolication.android.R8Mapping.Member;

import java.util.Optional;

/**
 * Reads the line of a method: {@code 1:3:void com.example.Other.run(int):12:14 -> a}. The lines and the class are
 * optional.
 */
final class R8MemberLine {
    private static final String ARROW = " -> ";

    private final String line;
    private int at;

    private R8MemberLine(String line, int at) {
        this.line = line;
        this.at = at;
    }

    record Parsed(String obfuscatedMethod, Member member) {}

    /** @param ownClass the class whose methods are being read */
    static Optional<Parsed> parse(String line, String ownClass) {
        int start = 0;
        while (start < line.length() && R8Mapping.isSpace(line.charAt(start))) {
            start++;
        }
        R8MemberLine reader = new R8MemberLine(line, start);
        Lines lines = reader.obfuscatedLines();
        Optional<Parsed> member = lines == null ? Optional.empty() : reader.member(lines, ownClass);
        return member.isPresent() ? member : new R8MemberLine(line, start).member(null, ownClass);
    }

    private boolean take(char c) {
        if (at < line.length() && line.charAt(at) == c) {
            at++;
            return true;
        }
        return false;
    }

    /** @return whether a number was there; it wraps when it is too large */
    private boolean skipNumber() {
        int start = at;
        while (at < line.length() && line.charAt(at) >= '0' && line.charAt(at) <= '9') {
            at++;
        }
        return at > start;
    }

    private long number(int from, int to) {
        long value = 0;
        for (int i = from; i < to; i++) {
            value = value * 10 + line.charAt(i) - '0';
        }
        return value;
    }

    private Lines obfuscatedLines() {
        int first = at;
        if (!skipNumber() || !take(':')) {
            return null;
        }
        int last = at;
        return skipNumber() && take(':') ? new Lines(number(first, last - 1), number(last, at - 1)) : null;
    }

    private Optional<Parsed> member(Lines obfuscated, String ownClass) {
        int typeEnd = line.indexOf(' ', at);
        if (typeEnd <= at) {
            return Optional.empty();
        }
        int nameStart = typeEnd + 1;
        int nameEnd = nameStart;
        while (nameEnd < line.length() && line.charAt(nameEnd) != ' ' && line.charAt(nameEnd) != '(') {
            nameEnd++;
        }
        if (nameEnd == nameStart || nameEnd == line.length() || line.charAt(nameEnd) != '(') {
            return Optional.empty();
        }
        at = line.indexOf(')', nameEnd) + 1;
        if (at == 0) {
            return Optional.empty();
        }
        Lines original = null;
        if (take(':')) {
            int first = at;
            if (!skipNumber()) {
                return Optional.empty();
            }
            long firstLine = number(first, at);
            long lastLine = firstLine;
            if (take(':')) {
                int last = at;
                if (!skipNumber()) {
                    return Optional.empty();
                }
                lastLine = number(last, at);
            }
            original = new Lines(firstLine, lastLine);
        }
        String renamed = line.startsWith(ARROW, at) ? line.substring(at + ARROW.length()) : "";
        if (renamed.isEmpty() || R8Mapping.hasSpace(renamed)) {
            return Optional.empty();
        }
        String name = line.substring(nameStart, nameEnd);
        int dot = name.lastIndexOf('.');
        return Optional.of(new Parsed(renamed, new Member(dot < 0 ? ownClass : name.substring(0, dot),
                name.substring(dot + 1), obfuscated, original, false)));
    }
}
