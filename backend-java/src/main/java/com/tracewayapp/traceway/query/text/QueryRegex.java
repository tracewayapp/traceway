package com.tracewayapp.traceway.query.text;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * A regular expression with the semantics and error texts of Go's {@code regexp} package. RE2/J is a port of that
 * package; this class adds the limits Go has gained since (nesting and size) and skips the automaton for a pattern
 * that is only literal alternatives, the usual form of a dashboard variable.
 */
public final class QueryRegex {
    private static final int MAX_NESTING = 1000;
    private static final String META = "\\.+*?()[]{}^$|";

    /** An invalid pattern; the message is the one Go's {@code regexp.Compile} returns. */
    public static final class SyntaxException extends RuntimeException {
        SyntaxException(String message) {
            super(message, null, false, false);
        }
    }

    private final String source;
    private final Pattern pattern;
    private final Set<String> literals;

    private QueryRegex(String source, Pattern pattern, Set<String> literals) {
        this.source = source;
        this.pattern = pattern;
        this.literals = literals;
    }

    /** {@code regexp.Compile}. */
    public static QueryRegex compile(String source) {
        return new QueryRegex(source, pattern(source, 0), null);
    }

    /** A pattern that must match a whole string and whose dot matches a newline, as in a label matcher. */
    public static QueryRegex anchored(String source) {
        List<String> alternatives = literalAlternatives(source);
        if (alternatives != null) {
            return new QueryRegex(source, null, new HashSet<>(alternatives));
        }
        return new QueryRegex(source, pattern(source, Pattern.DOTALL), null);
    }

    /** The strings of a pattern like {@code api|web}, or null when it holds anything else. */
    public static List<String> literalAlternatives(String source) {
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c != '|' && META.indexOf(c) >= 0) {
                return null;
            }
        }
        return List.of(source.split("\\|", -1));
    }

    private static Pattern pattern(String source, int flags) {
        int depth = 0;
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '(' && ++depth > MAX_NESTING) {
                throw new SyntaxException("error parsing regexp: expression nests too deeply: `" + source + "`");
            } else if (c == ')') {
                depth--;
            }
        }
        try {
            return Pattern.compile(source, flags);
        } catch (PatternSyntaxException e) {
            // RE2/J applies the flags as a prefix and quotes it in the message.
            throw new SyntaxException(e.getMessage().replace("`(?s)", "`"));
        }
    }

    public String source() {
        return source;
    }

    /** Whether the pattern matches the whole string. */
    public boolean matches(String s) {
        return literals != null ? literals.contains(s) : pattern.matches(s);
    }

    /** Whether the pattern matches anywhere in the string. */
    public boolean find(CharSequence s) {
        return pattern.matcher(s).find();
    }

    /**
     * {@code FindAllStringSubmatchIndex}: up to {@code limit} matches as the start and end of the match and of each group,
     * -1 for a group without one. Unlike {@link java.util.regex.Matcher}, no empty match follows directly on a match.
     */
    public List<int[]> findAll(String s, int limit) {
        List<int[]> found = new ArrayList<>();
        com.google.re2j.Matcher matcher = pattern.matcher(s);
        int position = 0;
        int previousEnd = -1;
        while (found.size() < limit && position <= s.length() && matcher.find(position)) {
            int start = matcher.start();
            int end = matcher.end();
            boolean accepted = true;
            if (end == position) {
                accepted = start != previousEnd;
                position = end < s.length() ? end + Character.charCount(s.codePointAt(end)) : end + 1;
            } else {
                position = end;
            }
            previousEnd = end;
            if (accepted) {
                int[] groups = new int[2 * matcher.groupCount() + 2];
                for (int i = 0; i <= matcher.groupCount(); i++) {
                    groups[2 * i] = matcher.start(i);
                    groups[2 * i + 1] = matcher.end(i);
                }
                found.add(groups);
            }
        }
        return found;
    }

    /** The RE2/J pattern, for submatches. Only patterns from {@link #compile} always have one. */
    public Pattern pattern() {
        return pattern;
    }

    /** {@code Regexp.Expand}: the template with {@code $1}, {@code $name} and {@code ${name}} replaced by submatches. */
    public String expand(String template, com.google.re2j.Matcher match) {
        return expand(template, match.groupCount(), match::group);
    }

    /** {@link #expand(String, com.google.re2j.Matcher)} for a match of {@link #findAll}. */
    public String expand(String template, String s, int[] groups) {
        return expand(template, groups.length / 2 - 1, i -> groups[2 * i] < 0 ? null : s.substring(groups[2 * i], groups[2 * i + 1]));
    }

    private String expand(String template, int count, IntFunction<String> group) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < template.length()) {
            int dollar = template.indexOf('$', i);
            if (dollar < 0) {
                break;
            }
            out.append(template, i, dollar);
            i = dollar;
            if (i + 1 < template.length() && template.charAt(i + 1) == '$') {
                out.append('$');
                i += 2;
                continue;
            }
            boolean brace = i + 1 < template.length() && template.charAt(i + 1) == '{';
            int start = i + (brace ? 2 : 1);
            int end = start;
            while (end < template.length() && isWord(template.codePointAt(end))) {
                end += Character.charCount(template.codePointAt(end));
            }
            boolean closed = !brace || end < template.length() && template.charAt(end) == '}';
            if (end == start || !closed) {
                // Malformed: the dollar sign is literal.
                out.append('$');
                i++;
                continue;
            }
            appendGroup(out, template.substring(start, end), count, group);
            i = brace ? end + 1 : end;
        }
        return out.append(template, i, template.length()).toString();
    }

    private static boolean isWord(int c) {
        return c == '_' || Character.isLetter(c) || Character.getType(c) == Character.DECIMAL_DIGIT_NUMBER;
    }

    private void appendGroup(StringBuilder out, String name, int count, IntFunction<String> group) {
        String value = null;
        int number = groupNumber(name);
        if (number >= 0) {
            value = number <= count ? group.apply(number) : null;
        } else {
            Integer index = pattern.namedGroups().get(name);
            value = index == null ? null : group.apply(index);
        }
        if (value != null) {
            out.append(value);
        }
    }

    private static int groupNumber(String name) {
        long number = 0;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < '0' || c > '9' || number >= 100_000_000) {
                return -1;
            }
            number = number * 10 + c - '0';
        }
        // Go refuses numbers with a leading zero.
        return name.charAt(0) == '0' && name.length() > 1 ? -1 : (int) number;
    }
}
