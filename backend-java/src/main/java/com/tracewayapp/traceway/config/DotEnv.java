package com.tracewayapp.traceway.config;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a {@code .env} file as godotenv does, whose quirks existing files rely on: a later line wins, a variable is
 * replaced by a value of the same file and never by one of the environment, and one mistake makes the whole file void.
 */
final class DotEnv {
    private static final Pattern ESCAPE = Pattern.compile("\\\\(.)", Pattern.DOTALL);
    private static final Pattern VARIABLE = Pattern.compile("(\\\\)?\\$\\(?\\{?([A-Z0-9_]+)?\\}?");

    private final String text;
    private final Map<String, String> values = new HashMap<>();
    private int at;

    static final class SyntaxException extends Exception {
        private static final long serialVersionUID = 1L;

        SyntaxException(String message) {
            super(message);
        }
    }

    private DotEnv(String text) {
        this.text = text;
    }

    static Map<String, String> parse(String content) throws SyntaxException {
        DotEnv file = new DotEnv(content.replace("\r\n", "\n"));
        while (file.toNextStatement()) {
            String name = file.name();
            file.values.put(name, file.value());
        }
        return file.values;
    }

    private boolean toNextStatement() {
        while (at < text.length()) {
            char c = text.charAt(at);
            if (c == '#') {
                int end = text.indexOf('\n', at);
                at = end < 0 ? text.length() : end;
            } else if (c == '\n' || isSpace(c) || Character.isWhitespace(c)) {
                at++;
            } else {
                return true;
            }
        }
        return false;
    }

    private String name() throws SyntaxException {
        if (text.startsWith("export", at) && at + 6 < text.length() && isSpace(text.charAt(at + 6))) {
            at += 6;
            skipSpaces();
            if (at == text.length()) {
                throw new SyntaxException("export of nothing");
            }
        }
        int start = at;
        for (; at < text.length(); at++) {
            char c = text.charAt(at);
            if (c == '=' || c == ':') {
                String name = text.substring(start, at++).stripTrailing();
                skipSpaces();
                return name;
            }
            if (!isSpace(c) && !(c < 128 && Character.isLetterOrDigit(c)) && c != '_' && c != '.') {
                throw new SyntaxException("unexpected character " + c + " in a variable name");
            }
        }
        // What the last line says without a separator is the value of nothing.
        at = start;
        return "";
    }

    private String value() throws SyntaxException {
        if (at < text.length() && (text.charAt(at) == '"' || text.charAt(at) == '\'')) {
            return quoted(text.charAt(at));
        }
        int end = at;
        while (end < text.length() && text.charAt(end) != '\n' && text.charAt(end) != '\r') {
            end++;
        }
        String line = text.substring(at, end);
        at = end;
        for (int i = line.length() - 1; i > 0; i--) {
            if (line.charAt(i) == '#' && isSpace(line.charAt(i - 1))) {
                line = line.substring(0, i);
                break;
            }
        }
        return withVariables(line.strip());
    }

    private String quoted(char quote) throws SyntaxException {
        for (int end = at + 1; end < text.length(); end++) {
            if (text.charAt(end) == quote && text.charAt(end - 1) != '\\') {
                int from = at;
                int to = end;
                at = end + 1;
                while (to > from && text.charAt(to - 1) == quote) {
                    to--;
                }
                while (from < to && text.charAt(from) == quote) {
                    from++;
                }
                String value = text.substring(from, to);
                return quote == '"' ? withVariables(unescaped(value)) : value;
            }
        }
        throw new SyntaxException("unterminated quoted value");
    }

    /** {@code \$} stays as it is: it keeps a variable from being replaced. */
    private static String unescaped(String value) {
        return ESCAPE.matcher(value).replaceAll(match -> Matcher.quoteReplacement(switch (match.group(1)) {
            case "n" -> "\n";
            case "r" -> "\r";
            case "$" -> match.group();
            case String other -> other;
        }));
    }

    private String withVariables(String value) {
        return VARIABLE.matcher(value).replaceAll(match -> Matcher.quoteReplacement(
                match.group(1) != null ? match.group().substring(1)
                : match.group(2) != null ? values.getOrDefault(match.group(2), "") : match.group()));
    }

    private void skipSpaces() {
        while (at < text.length() && isSpace(text.charAt(at))) {
            at++;
        }
    }

    /** White space within a line. */
    private static boolean isSpace(char c) {
        return switch (c) {
            case '\t', '\u000b', '\f', '\r', ' ', '\u0085', '\u00a0' -> true;
            default -> false;
        };
    }
}
