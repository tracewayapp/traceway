package com.tracewayapp.traceway.queries.promql.parser;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Splits PromQL into tokens. What a character means depends on where it stands (inside braces, brackets, a series
 * description), so the lexer is a state machine that hands out one token at a time.
 */
final class Lexer {
    private static final int EOF = -1;
    private static final int INVALID = 0xFFFD;

    private static final Map<String, TokenType> KEYWORDS = new HashMap<>();
    private static final Map<String, TokenType> HISTOGRAM_KEYS = Map.ofEntries(
        Map.entry("sum", TokenType.SUM_DESC),
        Map.entry("count", TokenType.COUNT_DESC),
        Map.entry("schema", TokenType.SCHEMA_DESC),
        Map.entry("offset", TokenType.OFFSET_DESC),
        Map.entry("n_offset", TokenType.NEGATIVE_OFFSET_DESC),
        Map.entry("buckets", TokenType.BUCKETS_DESC),
        Map.entry("n_buckets", TokenType.NEGATIVE_BUCKETS_DESC),
        Map.entry("z_bucket", TokenType.ZERO_BUCKET_DESC),
        Map.entry("z_bucket_w", TokenType.ZERO_BUCKET_WIDTH_DESC),
        Map.entry("custom_values", TokenType.CUSTOM_VALUES_DESC),
        Map.entry("counter_reset_hint", TokenType.COUNTER_RESET_HINT_DESC));
    private static final Map<String, TokenType> RESET_HINTS = Map.of(
        "unknown", TokenType.UNKNOWN_COUNTER_RESET,
        "reset", TokenType.COUNTER_RESET,
        "not_reset", TokenType.NOT_COUNTER_RESET,
        "gauge", TokenType.GAUGE_TYPE);
    private static final Map<String, TokenType> DURATION_KEYWORDS = Map.of(
        "step", TokenType.STEP, "range", TokenType.RANGE, "max_of", TokenType.MAX_OF, "min_of", TokenType.MIN_OF);

    static {
        for (TokenType type : TokenType.values()) {
            String text = type.text();
            if (text != null && Character.isLetter(text.charAt(0)) && type != TokenType.TIMES) {
                KEYWORDS.put(text, type);
            }
        }
        KEYWORDS.put("inf", TokenType.NUMBER);
        KEYWORDS.put("nan", TokenType.NUMBER);
    }

    private enum State {
        STATEMENTS, INSIDE_BRACES, HISTOGRAM, HISTOGRAM_KEY, BUCKETS, VALUES, SPACE, COMMENT, STRING, RAW_STRING, ESCAPE,
        NUMBER, NUMBER_OR_DURATION, KEYWORD_OR_IDENTIFIER, IDENTIFIER, DURATION_EXPRESSION, DONE
    }

    private enum HistogramState { NONE, OPEN, TIMES, ADD, SUBTRACT }

    private final byte[] input;
    private final boolean seriesDescription;
    private final boolean unquotedUtf8Names;

    private State state = State.STATEMENTS;
    private int position;
    private int start;
    private int width;
    private int lastPosition;
    private Item item;

    private int parenDepth;
    private boolean braceOpen;
    private boolean bracketOpen;
    private boolean colonSeen;
    private boolean durationSeen;
    private int quote;
    private HistogramState histogram = HistogramState.NONE;

    Lexer(String input, boolean seriesDescription, boolean unquotedUtf8Names) {
        this.input = input.getBytes(StandardCharsets.UTF_8);
        this.seriesDescription = seriesDescription;
        this.unquotedUtf8Names = unquotedUtf8Names;
    }

    Item next() {
        item = null;
        if (state == State.DONE) {
            emit(TokenType.EOF);
        }
        while (item == null) {
            state = step(state);
        }
        lastPosition = item.position();
        return item;
    }

    /** Where the current token starts, which is where an error token is reported. */
    int start() {
        return start;
    }

    int length() {
        return input.length;
    }

    private State step(State current) {
        return switch (current) {
            case STATEMENTS -> statements();
            case INSIDE_BRACES -> insideBraces();
            case HISTOGRAM -> histogram();
            case HISTOGRAM_KEY -> histogramKey();
            case BUCKETS -> buckets();
            case VALUES -> values();
            case SPACE -> space();
            case COMMENT -> comment();
            case STRING -> string();
            case RAW_STRING -> rawString();
            case ESCAPE -> escape();
            case NUMBER -> number();
            case NUMBER_OR_DURATION -> numberOrDuration();
            case KEYWORD_OR_IDENTIFIER -> keywordOrIdentifier();
            case IDENTIFIER -> identifier();
            case DURATION_EXPRESSION -> durationExpression();
            case DONE -> throw new IllegalStateException();
        };
    }

    private int read() {
        if (position >= input.length) {
            width = 0;
            return EOF;
        }
        int first = input[position] & 0xff;
        if (first < 0x80) {
            width = 1;
            position++;
            return first;
        }
        return readMultibyte(first);
    }

    // The bytes come from a String, so they are valid UTF-8.
    private int readMultibyte(int first) {
        width = first < 0xE0 ? 2 : first < 0xF0 ? 3 : 4;
        int rune = first & (0xFF >> width + 1);
        for (int i = 1; i < width; i++) {
            rune = rune << 6 | input[position + i] & 0x3F;
        }
        position += width;
        return rune;
    }

    private int peek() {
        int rune = read();
        back();
        return rune;
    }

    private void back() {
        position -= width;
    }

    private String text() {
        return new String(input, start, position - start, StandardCharsets.UTF_8);
    }

    private void emit(TokenType type) {
        item = new Item(type, start, text());
        start = position;
    }

    private State emit(TokenType type, State next) {
        emit(type);
        return next;
    }

    private State error(String message) {
        item = new Item(TokenType.ERROR, start, message);
        return State.DONE;
    }

    private State error(String message, State next) {
        error(message);
        return next;
    }

    private boolean accept(String valid) {
        if (contains(valid, read())) {
            return true;
        }
        back();
        return false;
    }

    private static boolean contains(String valid, int rune) {
        return rune >= 0 && valid.indexOf(rune) >= 0;
    }

    private boolean atComment() {
        return position < input.length && input[position] == '#';
    }

    private State statements() {
        if (histogram != HistogramState.NONE) {
            return State.HISTOGRAM;
        }
        if (braceOpen) {
            return State.INSIDE_BRACES;
        }
        if (atComment()) {
            return State.COMMENT;
        }
        int r = read();
        switch (r) {
            case EOF:
                if (parenDepth != 0) {
                    return error("unclosed left parenthesis");
                }
                if (bracketOpen) {
                    return error("unclosed left bracket");
                }
                return emit(TokenType.EOF, State.DONE);
            case ',':
                return emit(TokenType.COMMA, State.STATEMENTS);
            case '*':
                return emit(TokenType.MUL, State.STATEMENTS);
            case '/':
                return emit(TokenType.DIV, State.STATEMENTS);
            case '%':
                return emit(TokenType.MOD, State.STATEMENTS);
            case '+':
                return emit(TokenType.ADD, State.STATEMENTS);
            case '-':
                return emit(TokenType.SUB, State.STATEMENTS);
            case '^':
                return emit(TokenType.POW, State.STATEMENTS);
            case '@':
                return emit(TokenType.AT, State.STATEMENTS);
            case '=':
                if (peek() == '~') {
                    return error("unexpected character after '=': '~'");
                }
                return emit(accept("=") ? TokenType.EQLC : TokenType.EQL, State.STATEMENTS);
            case '!':
                int after = read();
                if (after != '=') {
                    return error("unexpected character after '!': " + quoted(after));
                }
                return emit(TokenType.NEQ, State.STATEMENTS);
            case '<':
                return emit(accept("=") ? TokenType.LTE : accept("/") ? TokenType.TRIM_UPPER : TokenType.LSS, State.STATEMENTS);
            case '>':
                return emit(accept("=") ? TokenType.GTE : accept("/") ? TokenType.TRIM_LOWER : TokenType.GTR, State.STATEMENTS);
            case '"', '\'':
                quote = r;
                return State.STRING;
            case '`':
                quote = r;
                return State.RAW_STRING;
            case '(':
                parenDepth++;
                return emit(TokenType.LEFT_PAREN, State.STATEMENTS);
            case ')':
                return rightParen(State.STATEMENTS);
            case '{':
                braceOpen = true;
                return emit(TokenType.LEFT_BRACE, State.INSIDE_BRACES);
            case '[':
                return leftBracket();
            case ']':
                if (!bracketOpen) {
                    return error("unexpected right bracket ']'");
                }
                bracketOpen = false;
                return emit(TokenType.RIGHT_BRACKET, State.STATEMENTS);
            default:
                break;
        }
        if (isSpace(r)) {
            return State.SPACE;
        }
        if (isDigit(r) || r == '.' && isDigit(peek())) {
            back();
            return State.NUMBER_OR_DURATION;
        }
        if (isNameStart(r) || r == ':') {
            return nameOrColon(r);
        }
        return error("unexpected character: " + quoted(r));
    }

    private State rightParen(State next) {
        emit(TokenType.RIGHT_PAREN);
        parenDepth--;
        return parenDepth < 0 ? error("unexpected right parenthesis ')'") : next;
    }

    private State leftBracket() {
        if (bracketOpen) {
            return error("unexpected left bracket '['");
        }
        colonSeen = false;
        durationSeen = false;
        emit(TokenType.LEFT_BRACKET);
        if (isSpace(peek())) {
            skipSpaces();
        }
        bracketOpen = true;
        return State.DURATION_EXPRESSION;
    }

    private State nameOrColon(int r) {
        if (!bracketOpen) {
            back();
            return State.KEYWORD_OR_IDENTIFIER;
        }
        if (r == ':') {
            if (colonSeen) {
                return error("unexpected colon ':'");
            }
            colonSeen = true;
            return emit(TokenType.COLON, State.STATEMENTS);
        }
        if (isDurationKeywordStart(r) && durationKeyword()) {
            return State.STATEMENTS;
        }
        return error("unexpected character: " + quoted(r) + ", expected ':'");
    }

    private State histogram() {
        HistogramState current = histogram;
        if (current == HistogramState.TIMES || current == HistogramState.ADD || current == HistogramState.SUBTRACT) {
            histogram = HistogramState.NONE;
            read();
            return emit(current == HistogramState.TIMES ? TokenType.TIMES
                : current == HistogramState.ADD ? TokenType.ADD : TokenType.SUB, State.VALUES);
        }
        if (bracketOpen) {
            return State.BUCKETS;
        }
        int r = read();
        if (isSpace(r)) {
            return emit(TokenType.SPACE, State.SPACE);
        }
        if (isAlpha(r)) {
            back();
            return State.HISTOGRAM_KEY;
        }
        if (isDigit(r)) {
            back();
            return State.NUMBER;
        }
        switch (r) {
            case ':':
                return emit(TokenType.COLON, State.HISTOGRAM);
            case '-':
                return emit(TokenType.SUB, State.HISTOGRAM);
            case '[':
                bracketOpen = true;
                colonSeen = false;
                durationSeen = false;
                return emit(TokenType.LEFT_BRACKET, State.BUCKETS);
            case '}':
                if (accept("}")) {
                    return closeHistogram();
                }
                break;
            default:
                break;
        }
        return error("histogram description incomplete unexpected: " + quoted(r));
    }

    private State closeHistogram() {
        emit(TokenType.CLOSE_HIST);
        histogram = switch (peek()) {
            case 'x' -> HistogramState.TIMES;
            case '+' -> HistogramState.ADD;
            case '-' -> HistogramState.SUBTRACT;
            default -> HistogramState.NONE;
        };
        return histogram == HistogramState.NONE ? State.VALUES : State.HISTOGRAM;
    }

    private State histogramKey() {
        while (isAlpha(read())) {
            // The whole word belongs to the key.
        }
        back();
        String word = text();
        String lower = word.toLowerCase(Locale.ROOT);
        TokenType key = HISTOGRAM_KEYS.get(lower);
        if (key != null) {
            return peek() == ':' ? emit(key, State.HISTOGRAM)
                : error("missing `:` for histogram descriptor", State.STATEMENTS);
        }
        if (KEYWORDS.get(lower) == TokenType.NUMBER) {
            return emit(TokenType.NUMBER, State.HISTOGRAM);
        }
        TokenType hint = RESET_HINTS.get(lower);
        if (hint != null) {
            return emit(hint, State.HISTOGRAM);
        }
        return error("bad histogram descriptor found: " + GoStrings.quote(word), State.STATEMENTS);
    }

    private State buckets() {
        int r = read();
        if (isSpace(r)) {
            return emit(TokenType.SPACE, State.SPACE);
        }
        if (r == '-') {
            return emit(TokenType.SUB, State.NUMBER);
        }
        if (isDigit(r)) {
            back();
            return State.NUMBER;
        }
        if (r == ']') {
            bracketOpen = false;
            return emit(TokenType.RIGHT_BRACKET, State.HISTOGRAM);
        }
        if (isAlpha(r)) {
            return KEYWORDS.get(text().toLowerCase(Locale.ROOT)) == TokenType.NUMBER
                ? emit(TokenType.NUMBER, State.STATEMENTS) : State.BUCKETS;
        }
        return error("invalid character in buckets description: " + quoted(r));
    }

    private State insideBraces() {
        if (atComment()) {
            return State.COMMENT;
        }
        int r = read();
        if (isSpace(r)) {
            return State.SPACE;
        }
        if (isNameStart(r)) {
            back();
            return State.IDENTIFIER;
        }
        switch (r) {
            case EOF:
                return error("unexpected end of input inside braces");
            case ',':
                return emit(TokenType.COMMA, State.INSIDE_BRACES);
            case '"', '\'':
                quote = r;
                return State.STRING;
            case '`':
                quote = r;
                return State.RAW_STRING;
            case '=':
                return emit(accept("~") ? TokenType.EQL_REGEX : TokenType.EQL, State.INSIDE_BRACES);
            case '!':
                int after = read();
                if (after == '~') {
                    return emit(TokenType.NEQ_REGEX, State.INSIDE_BRACES);
                }
                if (after == '=') {
                    return emit(TokenType.NEQ, State.INSIDE_BRACES);
                }
                return error("unexpected character after '!' inside braces: " + quoted(after));
            case '{':
                return error("unexpected left brace '{'");
            case '}':
                braceOpen = false;
                return emit(TokenType.RIGHT_BRACE, seriesDescription ? State.VALUES : State.STATEMENTS);
            default:
                return error("unexpected character inside braces: " + quoted(r));
        }
    }

    private State values() {
        if (histogram != HistogramState.NONE) {
            return State.HISTOGRAM;
        }
        int r = read();
        if (isSpace(r)) {
            emit(TokenType.SPACE);
            space();
            return State.VALUES;
        }
        if (isDigit(r) || r == '.' && isDigit(peek())) {
            back();
            number();
            return State.VALUES;
        }
        switch (r) {
            case EOF:
                return State.STATEMENTS;
            case '{':
                if (accept("{")) {
                    histogram = HistogramState.OPEN;
                    return emit(TokenType.OPEN_HIST, State.HISTOGRAM);
                }
                break;
            case '+':
                return emit(TokenType.ADD, State.VALUES);
            case '-':
                return emit(TokenType.SUB, State.VALUES);
            case 'x':
                return emit(TokenType.TIMES, State.VALUES);
            case '_':
                return emit(TokenType.BLANK, State.VALUES);
            default:
                break;
        }
        if (isAlpha(r)) {
            back();
            return State.KEYWORD_OR_IDENTIFIER;
        }
        return error("unexpected character in series sequence: " + quoted(r));
    }

    private State string() {
        while (true) {
            int r = read();
            if (r == '\\') {
                return State.ESCAPE;
            }
            if (r == INVALID) {
                return error("invalid UTF-8 rune", State.STRING);
            }
            if (r == EOF || r == '\n') {
                return error("unterminated quoted string");
            }
            if (r == quote) {
                return emit(TokenType.STRING, State.STATEMENTS);
            }
        }
    }

    private State rawString() {
        while (true) {
            int r = read();
            if (r == INVALID) {
                return error("invalid UTF-8 rune", State.RAW_STRING);
            }
            if (r == EOF) {
                return error("unterminated raw string", State.RAW_STRING);
            }
            if (r == quote) {
                return emit(TokenType.STRING, State.STATEMENTS);
            }
        }
    }

    private State escape() {
        int r = read();
        if (r == quote || contains("abfnrtv\\", r)) {
            return State.STRING;
        }
        int digits;
        int base = 16;
        long max = Character.MAX_CODE_POINT;
        if (r >= '0' && r <= '7') {
            digits = 3;
            base = 8;
            max = 255;
        } else if (r == 'x' || r == 'u' || r == 'U') {
            digits = r == 'x' ? 2 : r == 'u' ? 4 : 8;
            max = r == 'x' ? 255 : max;
            r = read();
        } else if (r == EOF) {
            return error("escape sequence not terminated", State.STRING);
        } else {
            return error("unknown escape sequence " + unicode(r), State.STRING);
        }
        long value = 0;
        for (int i = 0; i < digits; i++) {
            if (i > 0) {
                r = read();
            }
            int digit = r < 0x80 ? Character.digit(r, 16) : -1;
            if (digit < 0 || digit >= base) {
                return error(r == EOF ? "escape sequence not terminated"
                    : "illegal character " + unicode(r) + " in escape sequence", State.STRING);
            }
            value = value * base + digit;
        }
        value &= 0xffffffffL;
        if (value > max || value >= 0xD800 && value < 0xE000) {
            return error("escape sequence is an invalid Unicode code point", State.STRING);
        }
        return State.STRING;
    }

    private void skipSpaces() {
        while (isSpace(peek())) {
            read();
        }
        start = position;
    }

    private State space() {
        skipSpaces();
        return State.STATEMENTS;
    }

    private State comment() {
        position++;
        int r;
        do {
            r = read();
        } while (r != '\r' && r != '\n' && r != EOF);
        back();
        return emit(TokenType.COMMENT, State.STATEMENTS);
    }

    private State number() {
        return scanNumber() ? emit(TokenType.NUMBER, State.STATEMENTS)
            : error("bad number syntax: " + GoStrings.quote(text()));
    }

    private State numberOrDuration() {
        if (scanNumber()) {
            return emit(TokenType.NUMBER, State.STATEMENTS);
        }
        if (scanDuration()) {
            back();
            return emit(TokenType.DURATION, State.STATEMENTS);
        }
        return error("bad number or duration syntax: " + GoStrings.quote(text()));
    }

    /** The units after a leading number; reads one character past the duration. */
    private boolean scanDuration() {
        if (!accept("smhdwy")) {
            return false;
        }
        accept("s");
        while (accept("0123456789")) {
            while (accept("0123456789")) {
                // A number may have any length.
            }
            if (!accept("smhdw")) {
                return false;
            }
            accept("s");
        }
        return !isAlphaNumeric(read());
    }

    private boolean scanNumber() {
        int initial = position;
        String digits = "0123456789";
        if (!seriesDescription && accept("0") && accept("xX")) {
            accept("_");
            digits = "0123456789abcdefABCDEF";
        }
        accept(".");
        accept(digits);
        boolean dotSeen = false;
        boolean exponentSeen = false;
        while (contains(digits + "._eE", peek())) {
            if (dotSeen && accept(".") || exponentSeen && accept("eE")) {
                return false;
            }
            if (accept(".")) {
                dotSeen = true;
                if (accept("_.") || digits.length() > 10) {
                    return false;
                }
            } else if (accept("eE")) {
                exponentSeen = true;
                accept("+-");
                if (accept("._eE") || peek() == EOF) {
                    return false;
                }
            } else if (accept("_")) {
                if (accept("._eE") || peek() == EOF) {
                    return false;
                }
            } else {
                while (accept(digits)) {
                    // All consecutive digits.
                }
            }
        }
        if (position == initial) {
            return false;
        }
        int after = peek();
        return seriesDescription && after == 'x' || !isAlphaNumeric(after);
    }

    private State identifier() {
        while (isNameContinue(read())) {
            // The whole name.
        }
        back();
        return emit(TokenType.IDENTIFIER, State.STATEMENTS);
    }

    private State keywordOrIdentifier() {
        int r;
        do {
            r = read();
        } while (isNameContinue(r) || r == ':');
        back();
        String word = text();
        TokenType keyword = KEYWORDS.get(lowerAscii(word));
        boolean fill = keyword == TokenType.FILL || keyword == TokenType.FILL_LEFT || keyword == TokenType.FILL_RIGHT;
        if (keyword != null && !(fill && !parenFollows())) {
            emit(keyword);
        } else {
            emit(keyword != null || word.indexOf(':') < 0 ? TokenType.IDENTIFIER : TokenType.METRIC_IDENTIFIER);
        }
        return seriesDescription && peek() != '{' ? State.VALUES : State.STATEMENTS;
    }

    /** Lower case of A-Z only, so that a name with other letters is never taken for a keyword. */
    private static String lowerAscii(String word) {
        for (int i = 0; i < word.length(); i++) {
            if (word.charAt(i) >= 0x80) {
                return word;
            }
        }
        return word.toLowerCase(Locale.ROOT);
    }

    private boolean parenFollows() {
        for (int i = position; i < input.length; i++) {
            if (!isSpace(input[i])) {
                return input[i] == '(';
            }
        }
        return false;
    }

    private boolean durationKeyword() {
        while (isAlpha(read())) {
            // The whole word.
        }
        back();
        TokenType keyword = DURATION_KEYWORDS.get(text().toLowerCase(Locale.ROOT));
        if (keyword == null) {
            return false;
        }
        emit(keyword);
        return true;
    }

    private State durationExpression() {
        int r = read();
        if (isSpace(r)) {
            skipSpaces();
            return State.DURATION_EXPRESSION;
        }
        if (isDurationKeywordStart(r)) {
            if (durationKeyword()) {
                durationSeen = true;
                return State.DURATION_EXPRESSION;
            }
            return error("unexpected character in duration expression: " + quoted(r));
        }
        if (isDigit(r) || r == '.' && isDigit(peek())) {
            back();
            durationSeen = true;
            return State.NUMBER_OR_DURATION;
        }
        switch (r) {
            case EOF:
                return error("unexpected end of input in duration expression");
            case ']':
                bracketOpen = false;
                colonSeen = false;
                return emit(TokenType.RIGHT_BRACKET, State.STATEMENTS);
            case ':':
                emit(TokenType.COLON);
                if (!durationSeen) {
                    return error("unexpected colon before duration in duration expression");
                }
                if (colonSeen) {
                    return error("unexpected repeated colon in duration expression");
                }
                colonSeen = true;
                return State.DURATION_EXPRESSION;
            case '(':
                parenDepth++;
                return emit(TokenType.LEFT_PAREN, State.DURATION_EXPRESSION);
            case ')':
                return rightParen(State.DURATION_EXPRESSION);
            case '+':
                return emit(TokenType.ADD, State.DURATION_EXPRESSION);
            case '-':
                return emit(TokenType.SUB, State.DURATION_EXPRESSION);
            case '*':
                return emit(TokenType.MUL, State.DURATION_EXPRESSION);
            case '/':
                return emit(TokenType.DIV, State.DURATION_EXPRESSION);
            case '%':
                return emit(TokenType.MOD, State.DURATION_EXPRESSION);
            case '^':
                return emit(TokenType.POW, State.DURATION_EXPRESSION);
            case ',':
                return emit(TokenType.COMMA, State.DURATION_EXPRESSION);
            default:
                return error("unexpected character in duration expression: " + quoted(r));
        }
    }

    /**
     * The end of the parenthesis before the one the lexer has read last. An aggregation without a grouping only ends
     * once the token after it is known, and that token may be a closing parenthesis itself.
     */
    int previousRightParen(int fallback) {
        if (fallback <= 0 || fallback > input.length || lastPosition <= 0 || lastPosition >= input.length
            || input[lastPosition] != ')') {
            return fallback;
        }
        for (int i = lastPosition - 1; i > 0; i--) {
            if (input[i] == ')') {
                return i + 1;
            }
            if (!isSpace(input[i])) {
                return fallback;
            }
        }
        return fallback;
    }

    /** Whether the bytes around a binary operator are blank, for the position of the operator. */
    boolean isSpaceAt(int at) {
        return isSpace(input[at]);
    }

    private static String quoted(int rune) {
        return GoStrings.quoteRune(rune);
    }

    /** {@code %#U}: {@code U+0041 'A'}. */
    private static String unicode(int rune) {
        String code = "U+%04X".formatted(rune);
        return GoStrings.isPrint(rune) ? code + " '" + Character.toString(rune) + "'" : code;
    }

    private static boolean isSpace(int r) {
        return r == ' ' || r == '\t' || r == '\n' || r == '\r';
    }

    private static boolean isDigit(int r) {
        return r >= '0' && r <= '9';
    }

    private static boolean isAlpha(int r) {
        return r == '_' || r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z';
    }

    private static boolean isAlphaNumeric(int r) {
        return isAlpha(r) || isDigit(r);
    }

    private static boolean isDurationKeywordStart(int r) {
        return contains("srmSRM", r);
    }

    private boolean isNameStart(int r) {
        return isAlpha(r) || unquotedUtf8Names && r >= 0x80 && Character.isLetter(r);
    }

    private boolean isNameContinue(int r) {
        return isNameStart(r) || isDigit(r) || unquotedUtf8Names && r == '.';
    }
}
