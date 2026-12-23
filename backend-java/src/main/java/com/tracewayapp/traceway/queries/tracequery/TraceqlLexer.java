package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.text.GoDuration;
import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoStrings;
import com.tracewayapp.traceway.queries.tracequery.TraceqlToken.Kind;
import com.tracewayapp.traceway.queries.tracequery.TraceqlToken.Name;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

final class TraceqlLexer {
    /** Longest first, so that a prefix is never taken for the whole operator. */
    private static final String[] OPERATORS = {
        "!>>", "!<<", "&>>", "&<<",
        ">>", "<<", ">=", "<=", "!=", "=~", "!~", "&&", "||", "!>", "!<", "&>", "&<", "&~",
        "=", ">", "<", "!", "~", "{", "}", "(", ")", "[", "]", ",", "|", "+", "-", "*", "/", "%", "^"
    };
    private static final BigInteger MIN_MAGNITUDE = BigInteger.ONE.shiftLeft(63);

    private final String query;
    private final List<TraceqlToken> tokens = new ArrayList<>();
    private int at;
    /** The position of {@link #at} in bytes, counted along as the lexer moves on. */
    private int bytes;

    private TraceqlLexer(String query) {
        this.query = query;
    }

    /** Throws {@link TraceqlException}. The last token is always the end of the query. */
    static List<TraceqlToken> lex(String query) {
        TraceqlLexer lexer = new TraceqlLexer(query);
        while (lexer.at < query.length()) {
            if (isSpace(query.codePointAt(lexer.at))) {
                lexer.moveTo(lexer.at + 1);
            } else {
                lexer.next();
            }
        }
        lexer.tokens.add(new TraceqlToken(Kind.END, "", lexer.bytes, null));
        return lexer.tokens;
    }

    private static boolean isSpace(int c) {
        return Character.isBmpCodePoint(c) && com.tracewayapp.traceway.util.GoStrings.isSpace((char) c);
    }

    private static boolean isLetter(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static boolean isDigit(int c) {
        return c >= '0' && c <= '9';
    }

    /** What an attribute name may hold, as in Tempo: anything but space and the characters that end an expression. */
    private static boolean isOfName(int c) {
        return !isSpace(c) && "{}()=~!<>&|^,\"".indexOf(c) < 0;
    }

    private char peek(int index) {
        return index < query.length() ? query.charAt(index) : 0;
    }

    private TraceqlException error(String message) {
        return new TraceqlException("at position " + bytes + ": " + message);
    }

    private void moveTo(int end) {
        bytes += GoStrings.utf8Length(query.substring(at, end));
        at = end;
    }

    private void add(Kind kind, int end, Object content) {
        tokens.add(new TraceqlToken(kind, query.substring(at, end), bytes, content));
        moveTo(end);
    }

    private void next() {
        char c = query.charAt(at);
        if (c == '"' || c == '`') {
            Quoted quoted = quoted(at);
            add(Kind.LITERAL, quoted.end, new TraceValue.Text(quoted.value));
        } else if (isDigit(c) || c == '.' && startsDecimal()) {
            number();
        } else if (c == '.') {
            attribute("", at + 1, "the dot");
        } else if (c == '_' || isLetter(c)) {
            word();
        } else {
            operator();
        }
    }

    private record Quoted(String value, int end) {}

    /** The string that starts at an index. */
    private Quoted quoted(int start) {
        char quote = query.charAt(start);
        for (int i = start + 1; i < query.length(); i++) {
            char c = query.charAt(i);
            if (c == '\\' && quote == '"') {
                i++;
            } else if (c == quote) {
                String written = query.substring(start, i + 1);
                String value = quote == '`' ? query.substring(start + 1, i) : GoStrings.unquote(written);
                if (value == null) {
                    throw error("invalid string " + written);
                }
                return new Quoted(value, i + 1);
            }
        }
        throw error("unterminated string");
    }

    private void attribute(String scope, int start, String before) {
        String name = "";
        int end = start;
        if (peek(start) == '"') {
            try {
                Quoted quoted = quoted(start);
                name = quoted.value;
                end = quoted.end;
            } catch (TraceqlException e) {
                // Reported as a missing name.
            }
        } else {
            while (end < query.length() && isOfName(query.codePointAt(end))) {
                end += Character.charCount(query.codePointAt(end));
            }
            name = query.substring(start, end);
        }
        if (name.isEmpty()) {
            throw error("an attribute name must follow " + before);
        }
        add(Kind.ATTRIBUTE, end, new Name(scope, name, false));
    }

    private int endOfWord(int start) {
        int end = start;
        while (peek(end) == '_' || isLetter(peek(end)) || isDigit(peek(end))) {
            end++;
        }
        return end;
    }

    private void word() {
        int end = endOfWord(at);
        String word = query.substring(at, end);
        if (peek(end) == '.' && word.equals("parent")) {
            // Tempo parses parent. attributes but does not evaluate them.
            throw error("parent. attributes are not supported in TraceQL; relate spans with the structural operators, such as"
                + " { ... } > { ... }");
        }
        if (peek(end) == '.' && Attribute.isScope(word)) {
            attribute(word, end + 1, GoStrings.quote(word + "."));
        } else if (peek(end) == ':' && Intrinsic.isScope(word)) {
            int endOfName = endOfWord(end + 1);
            if (endOfName == end + 1) {
                throw error("an intrinsic name must follow " + GoStrings.quote(word + ":"));
            }
            add(Kind.ATTRIBUTE, endOfName, new Name(word, query.substring(end + 1, endOfName), true));
        } else {
            add(Kind.WORD, end, null);
        }
    }

    private void operator() {
        for (String operator : OPERATORS) {
            if (query.startsWith(operator, at)) {
                add(Kind.OPERATOR, at + operator.length(), null);
                return;
            }
        }
        throw error("unexpected character " + GoStrings.quoteRune(query.codePointAt(at)));
    }

    /** Whether the dot begins a number such as .5 and not an attribute such as .5xx. */
    private boolean startsDecimal() {
        if (!isDigit(peek(at + 1))) {
            return false;
        }
        int end = endOfNumber();
        try {
            read(end);
        } catch (TraceqlException e) {
            return false;
        }
        return end == query.length() || !isOfName(query.codePointAt(end)) || "+-*/%".indexOf(query.charAt(end)) >= 0;
    }

    private void number() {
        int end = endOfNumber();
        TraceValue value = read(end);
        add(value == null ? Kind.MIN_INTEGER : Kind.LITERAL, end, value);
    }

    private int endOfDigits() {
        int end = at;
        while (isDigit(peek(end)) || peek(end) == '.' || peek(end) == '_') {
            end++;
        }
        return end;
    }

    private boolean isExponent(int index) {
        char sign = peek(index + 1);
        return (peek(index) == 'e' || peek(index) == 'E') && (isDigit(sign) || (sign == '-' || sign == '+') && isDigit(peek(index + 2)));
    }

    private static boolean isOfUnit(char c) {
        return isLetter(c) || c == '\u00b5';
    }

    private int endOfNumber() {
        int end = endOfDigits();
        if (isExponent(end)) {
            end += 2;
            while (isDigit(peek(end))) {
                end++;
            }
        } else if (isOfUnit(peek(end))) {
            while (isOfUnit(peek(end)) || isDigit(peek(end)) || peek(end) == '.') {
                end++;
            }
        }
        return end;
    }

    /** The number up to {@code end}, null for 2^63, which only a minus sign makes an integer. */
    private TraceValue read(int end) {
        String text = query.substring(at, end);
        int digits = endOfDigits();
        if (digits < end && !isExponent(digits)) {
            return new TraceValue.Elapsed(duration(text));
        }
        String plain = text.replace("_", "");
        if (text.matches("[0-9_]*")) {
            BigInteger value = new BigInteger(plain);
            int order = value.compareTo(MIN_MAGNITUDE);
            if (order > 0) {
                throw error("integer " + GoStrings.quote(text) + " out of range");
            }
            return order == 0 ? null : new TraceValue.Int(value.longValue());
        }
        Double value = GoFloat.tryParse(plain);
        if (value == null) {
            throw error("invalid number " + GoStrings.quote(text));
        }
        return new TraceValue.Decimal(value);
    }

    private long duration(String text) {
        Long nanos = GoDuration.tryParse(text);
        if (nanos != null) {
            return nanos;
        }
        try {
            // Prometheus' durations have Tempo's units d, w and y as well.
            return GoDuration.parsePrometheus(text);
        } catch (GoDuration.InvalidException e) {
            throw error("invalid duration " + GoStrings.quote(text));
        }
    }
}
