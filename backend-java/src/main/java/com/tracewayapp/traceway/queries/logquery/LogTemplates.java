package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.queries.template.Function;
import com.tracewayapp.traceway.queries.template.GoMoment;
import com.tracewayapp.traceway.queries.template.Printer;
import com.tracewayapp.traceway.queries.template.Template;
import com.tracewayapp.traceway.queries.template.TemplateException;
import com.tracewayapp.traceway.queries.template.TimeLayout;
import com.tracewayapp.traceway.queries.template.Type;
import com.tracewayapp.traceway.queries.template.Value;
import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoMath;
import com.tracewayapp.traceway.queries.text.GoRegex;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BinaryOperator;
import java.util.function.DoubleBinaryOperator;
import java.util.function.DoubleUnaryOperator;
import java.util.function.LongBinaryOperator;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The templates of one {@code line_format} or {@code label_format} and the functions they can call: the part of Loki's
 * that needs no state beyond the line. It holds the line being rendered, as a query evaluates its lines one at a time.
 */
final class LogTemplates {
    /** What one template renders at most, in bytes: a formatter can expand even a short line many times. */
    private static final int MAX_OUTPUT = 64 << 10;
    private static final String TOO_LONG = "the template renders more than " + MAX_OUTPUT + " bytes";
    private static final int MAX_WIDTH = 1000;
    private static final int MAX_CAPTURES = 1 << 20;
    private static final Pattern VERB = Pattern.compile("(?s)%[-+# 0]*([0-9]*)(\\.[0-9]*)?(.)");
    /** Keeps {@code $$} together and expands at most one capture at a time. */
    private static final Pattern REPLACEMENT_PART = Pattern.compile("\\$\\$?[^$]*|[^$]+");
    private static final Map<String, Function> FUNCTIONS = new HashMap<>();

    static {
        strings();
        formatting();
        numbers();
        times();
    }

    private final Map<String, Function> functions = new HashMap<>(FUNCTIONS);
    private String line = "";
    private long nanos;

    LogTemplates() {
        functions.put("__line__", Function.of("__line__", a -> Value.of(line)));
        functions.put("__timestamp__", Function.of("__timestamp__", a -> Value.of(GoMoment.ofNanos(nanos))));
    }

    Template parse(String text) {
        return Template.parse(text, functions);
    }

    String render(Template template, String line, long nanos, Map<String, String> labels) {
        this.line = line;
        this.nanos = nanos;
        return template.render(labels, MAX_OUTPUT, TOO_LONG);
    }

    private static void add(String name, Function.Body body, Type... parameters) {
        FUNCTIONS.put(name, Function.of(name, body, parameters));
    }

    private static void text(String name, UnaryOperator<String> body) {
        add(name, a -> Value.of(body.apply(a.getFirst().string())), Type.STRING);
    }

    private static void text2(String name, BinaryOperator<String> body) {
        add(name, a -> Value.of(body.apply(a.get(0).string(), a.get(1).string())), Type.STRING, Type.STRING);
    }

    private static void sized(String name, java.util.function.BiFunction<Long, String, String> body) {
        add(name, a -> Value.of(body.apply(a.get(0).integer(), a.get(1).string())), Type.INT, Type.STRING);
    }

    private static void strings() {
        text("ToLower", s -> mapped(s, Character::toLowerCase));
        text("ToUpper", s -> mapped(s, Character::toUpperCase));
        text("lower", s -> mapped(s, Character::toLowerCase));
        text("upper", s -> mapped(s, Character::toUpperCase));
        text("title", LogTemplates::title);
        text("TrimSpace", com.tracewayapp.traceway.util.GoStrings::trimSpace);
        text("trim", com.tracewayapp.traceway.util.GoStrings::trimSpace);
        text2("Trim", (s, cut) -> trim(s, cut, true, true));
        text2("TrimLeft", (s, cut) -> trim(s, cut, true, false));
        text2("TrimRight", (s, cut) -> trim(s, cut, false, true));
        text2("trimAll", (cut, s) -> trim(s, cut, true, true));
        text2("TrimPrefix", LogTemplates::trimPrefix);
        text2("trimPrefix", (prefix, s) -> trimPrefix(s, prefix));
        text2("TrimSuffix", LogTemplates::trimSuffix);
        text2("trimSuffix", (suffix, s) -> trimSuffix(s, suffix));
        add("Replace", a -> Value.of(replace(a.get(0).string(), a.get(1).string(), a.get(2).string(), a.get(3).integer())),
            Type.STRING, Type.STRING, Type.STRING, Type.INT);
        add("replace", a -> Value.of(replace(a.get(2).string(), a.get(0).string(), a.get(1).string(), -1)),
            Type.STRING, Type.STRING, Type.STRING);
        add("contains", a -> Value.of(a.get(1).string().contains(a.get(0).string())), Type.STRING, Type.STRING);
        add("hasPrefix", a -> Value.of(a.get(1).string().startsWith(a.get(0).string())), Type.STRING, Type.STRING);
        add("hasSuffix", a -> Value.of(a.get(1).string().endsWith(a.get(0).string())), Type.STRING, Type.STRING);
        sized("repeat", (n, s) -> {
            int count = (int) Math.clamp(n, 0, 1000);
            if (count > 0 && GoStrings.utf8Length(s) > MAX_OUTPUT / count) {
                throw new TemplateException(TOO_LONG);
            }
            return s.repeat(count);
        });
        sized("trunc", LogTemplates::truncate);
        add("substr", a -> Value.of(substring(a.get(0).integer(), a.get(1).integer(), a.get(2).string())),
            Type.INT, Type.INT, Type.STRING);
        sized("indent", LogTemplates::indent);
        sized("nindent", (n, s) -> "\n" + indent(n, s));
        sized("alignLeft", (n, s) -> align(n, s, false));
        sized("alignRight", (n, s) -> align(n, s, true));
        FUNCTIONS.put("default", Function.variadic("default", a -> {
            Value given = a.size() < 2 ? Value.NIL : a.get(1);
            return given.isNil() || "".equals(given.data()) ? a.getFirst() : given;
        }, Type.ANY, Type.ANY));
        add("count", a -> {
            int count = regex(a.get(0).string()).findAll(a.get(1).string(), MAX_OUTPUT + 1).size();
            if (count > MAX_OUTPUT) {
                throw new TemplateException("too many regular expression matches");
            }
            return Value.ofInt(count);
        }, Type.STRING, Type.STRING);
        for (boolean literal : new boolean[] {false, true}) {
            add(literal ? "regexReplaceAllLiteral" : "regexReplaceAll",
                a -> Value.of(replaceAll(a.get(0).string(), a.get(1).string(), a.get(2).string(), literal)),
                Type.STRING, Type.STRING, Type.STRING);
        }
    }

    private static void formatted(String name, java.util.function.Function<List<Value>, String> format) {
        FUNCTIONS.put(name, Function.variadic(name, a -> {
            long left = MAX_OUTPUT;
            for (Value value : a) {
                left -= formattedSize(value, 0);
                requireRoom(left);
            }
            return Value.of(bounded(format.apply(a)));
        }, Type.ANY));
    }

    private static void formatting() {
        formatted("print", Printer::print);
        formatted("println", Printer::println);
        formatted("html", a -> Escapes.html(joined(a)));
        formatted("js", a -> Escapes.js(joined(a)));
        formatted("urlquery", a -> Escapes.query(joined(a)));
        FUNCTIONS.put("printf", Function.variadic("printf",
            a -> Value.of(printf(a.getFirst().string(), a.subList(1, a.size()))), Type.ANY, Type.STRING));
        text("urlencode", s -> {
            requireRoom(MAX_OUTPUT - GoStrings.utf8Length(s));
            return bounded(Escapes.query(s));
        });
        text("urldecode", s -> {
            try {
                return GoUrl.queryUnescape(s);
            } catch (GoUrl.EscapeException e) {
                throw new TemplateException(e.getMessage());
            }
        });
        text("b64enc", s -> {
            byte[] bytes = GoStrings.toBytes(s);
            requireRoom(MAX_OUTPUT - (bytes.length + 2) / 3 * 4L);
            return java.util.Base64.getEncoder().encodeToString(bytes);
        });
        text("b64dec", Escapes::decodeBase64);
    }

    private static void whole(String name, LongBinaryOperator body) {
        add(name, a -> Value.ofInt64(body.applyAsLong(toLong(a.get(0)), toLong(a.get(1)))), Type.ANY, Type.ANY);
    }

    private static void checked(String name, BinaryOperator<BigInteger> body) {
        whole(name, (a, b) -> {
            BigInteger result = body.apply(BigInteger.valueOf(a), BigInteger.valueOf(b));
            if (result.bitLength() > 63) {
                throw new TemplateException("integer overflow");
            }
            return result.longValue();
        });
    }

    private static void real(String name, DoubleBinaryOperator body) {
        add(name, a -> Value.of(body.applyAsDouble(toDouble(a.get(0)), toDouble(a.get(1)))), Type.ANY, Type.ANY);
    }

    private static void rounding(String name, DoubleUnaryOperator body) {
        add(name, a -> Value.of(body.applyAsDouble(toDouble(a.getFirst()))), Type.ANY);
    }

    private static void numbers() {
        add("int", a -> Value.ofInt64(toLong(a.getFirst())), Type.ANY);
        rounding("float64", f -> f);
        checked("add", BigInteger::add);
        checked("sub", BigInteger::subtract);
        checked("mul", BigInteger::multiply);
        whole("div", (a, b) -> b == 0 ? 0 : a / b);
        whole("mod", (a, b) -> b == 0 ? 0 : a % b);
        whole("max", Math::max);
        whole("min", Math::min);
        real("addf", Double::sum);
        real("subf", (a, b) -> a - b);
        real("mulf", (a, b) -> a * b);
        real("divf", (a, b) -> a / b);
        real("maxf", GoMath::max);
        real("minf", GoMath::min);
        rounding("ceil", Math::ceil);
        rounding("floor", Math::floor);
        rounding("round", GoMath::round);
    }

    private static void times() {
        FUNCTIONS.put("now", Function.of("now", a -> Value.of(GoMoment.of(Instant.now()).in(GoMoment.LOCAL))));
        add("unixEpoch", a -> Value.of(Long.toString(a.getFirst().time().seconds())), Type.TIME);
        add("unixEpochMillis", a -> Value.of(Long.toString(a.getFirst().time().unixMilli())), Type.TIME);
        add("unixEpochNanos", a -> Value.of(Long.toString(a.getFirst().time().unixNano())), Type.TIME);
        add("date", a -> Value.of(TimeLayout.format(a.get(1).time(), a.get(0).string())), Type.STRING, Type.TIME);
        add("toDate", a -> Value.of(date(a.get(0).string(), a.get(1).string(), GoMoment.LOCAL)), Type.STRING, Type.STRING);
        add("toDateInZone", a -> {
            GoMoment.Location zone = GoMoment.Location.load(a.get(1).string());
            return Value.of(date(a.get(0).string(), a.get(2).string(), zone == null ? GoMoment.UTC : zone));
        }, Type.STRING, Type.STRING, Type.STRING);
        add("unixToTime", a -> Value.of(unixTime(a.getFirst().string())), Type.STRING);
    }

    private static GoMoment date(String layout, String text, GoMoment.Location location) {
        GoMoment time = TimeLayout.parse(layout, text, location);
        return time == null ? GoMoment.ZERO : time;
    }

    private static GoMoment unixTime(String s) {
        Long n = GoStrings.tryParseLong(s);
        if (n == null) {
            throw new TemplateException("unixToTime: " + GoStrings.quote(s) + " is not a number");
        }
        return switch (s.length()) {
            case 10 -> new GoMoment(n, 0, GoMoment.UTC);
            case 13 -> GoMoment.ofNanos(n * 1_000_000);
            case 16 -> GoMoment.ofNanos(n * 1000);
            case 19 -> GoMoment.ofNanos(n);
            default -> throw new TemplateException("unixToTime: " + GoStrings.quote(s)
                + " is not a timestamp in seconds, milliseconds, microseconds or nanoseconds");
        };
    }

    private static void requireRoom(long left) {
        if (left < 0) {
            throw new TemplateException(TOO_LONG);
        }
    }

    private static String bounded(String s) {
        requireRoom(MAX_OUTPUT - GoStrings.utf8Length(s));
        return s;
    }

    /** What formatting adds at least. The same long text can be given many times, so it is counted before it is copied. */
    private static long formattedSize(Value value, int width) {
        if (value.type() == Type.STRING) {
            return Math.max(GoStrings.utf8Length(value.string()), width);
        }
        if (value.type() == Type.MAP) {
            long size = 0;
            for (Map.Entry<String, String> entry : value.map().entrySet()) {
                size += Math.max(width, GoStrings.utf8Length(entry.getKey())) + Math.max(width, GoStrings.utf8Length(entry.getValue())) + 2;
            }
            return size;
        }
        return width;
    }

    private static String printf(String format, List<Value> arguments) {
        bounded(format);
        long left = MAX_OUTPUT;
        int next = 0;
        Matcher verb = VERB.matcher(format);
        while (verb.find()) {
            String letter = verb.group(3);
            if (letter.equals("%")) {
                continue;
            }
            if (letter.equals("*") || letter.equals("[")) {
                throw new TemplateException("printf requires fixed widths and sequential arguments");
            }
            int width = size(verb.group(1));
            int precision = verb.group(2) == null ? 0 : size(verb.group(2).substring(1));
            if (Math.max(width, precision) > MAX_WIDTH) {
                throw new TemplateException("printf width or precision is over " + MAX_WIDTH);
            }
            if (next >= arguments.size()) {
                continue;
            }
            Value argument = arguments.get(next++);
            if (argument.type() == Type.STRING && verb.group(2) != null) {
                argument = Value.of(prefix(argument.string(), letter, precision));
            }
            left -= formattedSize(argument, width);
            requireRoom(left);
        }
        for (Value extra : arguments.subList(next, arguments.size())) {
            left -= formattedSize(extra, 0);
            requireRoom(left);
        }
        return bounded(Printer.printf(format, arguments));
    }

    private static int size(String digits) {
        String significant = digits.replaceFirst("^0+", "");
        return significant.isEmpty() ? 0 : significant.length() > 9 ? Integer.MAX_VALUE : Integer.parseInt(significant);
    }

    /** The part of a string its verb prints: precision counts characters except for hexadecimal output. */
    private static String prefix(String s, String verb, int precision) {
        return switch (verb) {
            case "x", "X" -> {
                byte[] bytes = GoStrings.toBytes(s);
                yield GoStrings.fromBytes(bytes, 0, Math.min(precision, bytes.length));
            }
            case "s", "q", "v" -> s.substring(0, offset(s, precision));
            default -> s;
        };
    }

    /** The one argument of an escaper as it is when it is a string, else all of them printed. */
    private static String joined(List<Value> values) {
        if (values.size() == 1 && values.getFirst().type() == Type.STRING) {
            return values.getFirst().string();
        }
        return Printer.print(values.stream().map(v -> v.isNil() ? Value.of("<no value>") : v).toList());
    }

    private static String mapped(String s, java.util.function.IntUnaryOperator map) {
        StringBuilder out = new StringBuilder(s.length());
        s.codePoints().forEach(c -> out.appendCodePoint(map.applyAsInt(c)));
        return GoStrings.toValidUtf8(out.toString());
    }

    private static boolean isSpace(int c) {
        return Character.isBmpCodePoint(c) && com.tracewayapp.traceway.util.GoStrings.isSpace((char) c);
    }

    private static String title(String s) {
        int[] previous = {' '};
        return mapped(s, c -> {
            boolean first = isSpace(previous[0]);
            previous[0] = c;
            return first ? Character.toTitleCase(c) : c;
        });
    }

    private static String trim(String s, String cut, boolean left, boolean right) {
        int start = 0;
        int end = s.length();
        while (left && start < end && cut.indexOf(s.codePointAt(start)) >= 0) {
            start += Character.charCount(s.codePointAt(start));
        }
        while (right && start < end && cut.indexOf(s.codePointBefore(end)) >= 0) {
            end -= Character.charCount(s.codePointBefore(end));
        }
        return s.substring(start, end);
    }

    private static String trimPrefix(String s, String prefix) {
        return s.startsWith(prefix) ? s.substring(prefix.length()) : s;
    }

    private static String trimSuffix(String s, String suffix) {
        return s.endsWith(suffix) ? s.substring(0, s.length() - suffix.length()) : s;
    }

    /** {@code strings.Replace}: at most {@code limit} times, always when it is negative. An empty text is found between characters. */
    private static String replace(String s, String old, String replacement, long limit) {
        long count = old.isEmpty() ? s.codePointCount(0, s.length()) + 1 : occurrences(s, old);
        if (limit >= 0) {
            count = Math.min(limit, count);
        }
        requireRoom(MAX_OUTPUT - GoStrings.utf8Length(s) - count * (GoStrings.utf8Length(replacement) - GoStrings.utf8Length(old)));
        StringBuilder out = new StringBuilder(s.length());
        int at = 0;
        for (long i = 0; i < count; i++) {
            int found = old.isEmpty() ? i == 0 ? 0 : s.offsetByCodePoints(at, 1) : s.indexOf(old, at);
            out.append(s, at, found).append(replacement);
            at = found + old.length();
        }
        return out.append(s, at, s.length()).toString();
    }

    private static long occurrences(String s, String part) {
        long count = 0;
        for (int i = s.indexOf(part); i >= 0; i = s.indexOf(part, i + part.length())) {
            count++;
        }
        return count;
    }

    private static GoRegex regex(String expression) {
        try {
            return GoRegex.compile(expression);
        } catch (GoRegex.SyntaxException e) {
            throw new TemplateException(e.getMessage());
        }
    }

    private static String replaceAll(String expression, String s, String replacement, boolean literal) {
        GoRegex regex = regex(expression);
        bounded(replacement);
        List<String> parts = new ArrayList<>();
        int limit = MAX_OUTPUT;
        if (!literal && replacement.contains("$")) {
            Matcher part = REPLACEMENT_PART.matcher(replacement);
            while (part.find()) {
                parts.add(part.group());
            }
            // Bounds the offsets of the captures even for empty matches of many groups.
            limit = Math.min(MAX_OUTPUT, MAX_CAPTURES / (regex.pattern().groupCount() + 1));
        }
        List<int[]> matches = regex.findAll(s, limit + 1);
        if (matches.size() > limit) {
            throw new TemplateException("too many regular expression " + (parts.isEmpty() ? "matches" : "captures"));
        }
        BoundedText out = new BoundedText();
        int last = 0;
        for (int[] match : matches) {
            out.append(s.substring(last, match[0]));
            last = match[1];
            if (parts.isEmpty()) {
                out.append(replacement);
            }
            for (String part : parts) {
                out.append(regex.expand(part, s, match));
            }
        }
        out.append(s.substring(last));
        return out.text.toString();
    }

    private static final class BoundedText {
        private final StringBuilder text = new StringBuilder();
        private long left = MAX_OUTPUT;

        void append(String s) {
            left -= GoStrings.utf8Length(s);
            requireRoom(left);
            text.append(s);
        }
    }

    /** Where the character {@code n} starts, the length of the text when it has fewer. */
    private static int offset(String s, long n) {
        if (n >= s.length()) {
            return s.length();
        }
        int at = 0;
        for (long i = 0; i < n && at < s.length(); i++) {
            at += Character.charCount(s.codePointAt(at));
        }
        return at;
    }

    /** The first {@code n} characters, or the last ones when it is negative. */
    private static String truncate(long n, String s) {
        if (n >= 0) {
            return s.substring(0, offset(s, n));
        }
        return n <= -s.length() ? s : s.substring(offset(s, Math.max(0, s.codePointCount(0, s.length()) + n)));
    }

    private static String substring(long start, long end, String s) {
        if (start < 0) {
            return s.substring(0, offset(s, end));
        }
        if (end >= 0 && start >= end) {
            return "";
        }
        String rest = s.substring(offset(s, start));
        return end < 0 ? rest : rest.substring(0, offset(rest, end - start));
    }

    private static String indent(long n, String s) {
        String pad = " ".repeat((int) Math.clamp(n, 0, 100));
        return pad + replace(s, "\n", "\n" + pad, -1);
    }

    private static String align(long n, String s, boolean right) {
        int width = (int) Math.clamp(n, 0, 1000);
        int length = s.codePointCount(0, s.length());
        if (length < width) {
            String pad = " ".repeat(width - length);
            return right ? pad + s : s + pad;
        }
        return right ? s.substring(offset(s, length - width)) : s.substring(0, offset(s, width));
    }

    private static double toDouble(Value value) {
        return switch (value.type()) {
            case FLOAT64 -> value.number();
            case INT, INT64 -> value.integer();
            case STRING -> GoFloat.parseLenient(com.tracewayapp.traceway.util.GoStrings.trimSpace(value.string()));
            case null, default -> 0;
        };
    }

    private static long toLong(Value value) {
        return switch (value.type()) {
            case INT, INT64 -> value.integer();
            case FLOAT64 -> GoMath.toLong(value.number());
            case STRING -> {
                Long n = GoStrings.tryParseLong(com.tracewayapp.traceway.util.GoStrings.trimSpace(value.string()));
                yield n != null ? n : GoMath.toLong(GoFloat.parseLenient(com.tracewayapp.traceway.util.GoStrings.trimSpace(value.string())));
            }
            case null, default -> 0;
        };
    }
}
