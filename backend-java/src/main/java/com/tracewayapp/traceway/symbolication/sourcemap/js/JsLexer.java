package com.tracewayapp.traceway.symbolication.sourcemap.js;

import static com.tracewayapp.traceway.symbolication.sourcemap.js.JsText.digitValue;
import static com.tracewayapp.traceway.symbolication.sourcemap.js.JsText.isDecimalDigit;
import static com.tracewayapp.traceway.symbolication.sourcemap.js.JsText.isIdentifierPart;
import static com.tracewayapp.traceway.symbolication.sourcemap.js.JsText.isIdentifierStart;
import static com.tracewayapp.traceway.symbolication.sourcemap.js.JsText.isLineTerminator;

import java.nio.charset.StandardCharsets;

/**
 * Scans the UTF-8 bytes of a bundle into tokens the way goja does. Positions are byte offsets.
 *
 * <p>The parser sometimes reads ahead, fails, and starts over from a {@link Mark}. An error met on such an attempt only
 * counts when the attempt is kept, so it is counted instead of thrown while a mark is open.
 */
abstract class JsLexer {
    private static final int EOF = -1;
    private static final int MAX_RUNE = 0x10FFFF;
    /** Nested arrow function defaults are read again on every level; a real bundle stays far below this factor. */
    private static final long MAX_REREAD_FACTOR = 16;
    private static final long REREAD_ALLOWANCE = 4 << 20;

    /** Most names of a minified bundle have one letter. */
    private static final String[] ASCII = asciiStrings();

    protected final byte[] src;

    protected Token token = Token.ILLEGAL;
    /** Where the current token starts. */
    protected int idx;
    protected boolean implicitSemicolon;
    protected boolean insertSemicolon;

    /** The text of a name, string or number token; empty for every other token. */
    private int literalFrom;
    private int literalTo;
    private boolean literalEscaped;
    private boolean literalUnicode;

    private int chr = ' ';
    private int chrOffset;
    private int offset;

    private int errors;
    private int openMarks;
    private long rereadBytes;

    JsLexer(byte[] src) {
        this.src = src;
    }

    private static String[] asciiStrings() {
        String[] strings = new String[0x80];
        for (char c = 0; c < strings.length; c++) {
            strings[c] = String.valueOf(c);
        }
        return strings;
    }

    abstract boolean isBindingName(Token token);

    // ---- errors and backtracking ----------------------------------------------------------------------------

    record Mark(Token token, int idx, int literalFrom, int literalTo, boolean literalEscaped, boolean literalUnicode,
            boolean implicitSemicolon, boolean insertSemicolon, int chr, int chrOffset, int offset, int errors) {}

    protected final void error(String message) throws JsSyntaxException {
        errors++;
        if (openMarks == 0) {
            throw new JsSyntaxException(message);
        }
    }

    protected final boolean hasErrors() {
        return errors > 0;
    }

    protected final Mark mark() {
        openMarks++;
        return state();
    }

    /** Goes on from here for good: errors since the mark now count. */
    protected final void keep() throws JsSyntaxException {
        openMarks--;
        if (openMarks == 0 && errors > 0) {
            throw new JsSyntaxException("syntax error");
        }
    }

    /** Starts over from the mark, which stays open. */
    protected final void rewind(Mark mark) throws JsSyntaxException {
        rereadBytes += offset - mark.offset;
        if (rereadBytes > MAX_REREAD_FACTOR * src.length + REREAD_ALLOWANCE) {
            throw new JsSyntaxException("too much backtracking");
        }
        restore(mark);
        errors = mark.errors;
    }

    private Mark state() {
        return new Mark(token, idx, literalFrom, literalTo, literalEscaped, literalUnicode, implicitSemicolon,
                insertSemicolon, chr, chrOffset, offset, errors);
    }

    private void restore(Mark mark) {
        token = mark.token;
        idx = mark.idx;
        literalFrom = mark.literalFrom;
        literalTo = mark.literalTo;
        literalEscaped = mark.literalEscaped;
        literalUnicode = mark.literalUnicode;
        implicitSemicolon = mark.implicitSemicolon;
        insertSemicolon = mark.insertSemicolon;
        chr = mark.chr;
        chrOffset = mark.chrOffset;
        offset = mark.offset;
    }

    // ---- tokens ---------------------------------------------------------------------------------------------

    protected final void next() throws JsSyntaxException {
        token = scan();
    }

    /** The token after the current one. */
    protected final Token peek() throws JsSyntaxException {
        Mark here = state();
        Token following = scan();
        restore(here);
        return following;
    }

    /** Where the character after the current token starts. */
    protected final int position() {
        return chrOffset;
    }

    protected final int literalEnd() {
        return literalTo;
    }

    protected final boolean literalIs(String text) {
        if (literalTo - literalFrom != text.length()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (src[literalFrom + i] != text.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    protected final String literal() {
        return new String(src, literalFrom, literalTo - literalFrom, StandardCharsets.UTF_8);
    }

    /** The name, or the text of a string, with its escapes decoded. */
    protected final String value() throws JsSyntaxException {
        if (literalTo - literalFrom == 1 && src[literalFrom] >= 0) {
            return ASCII[src[literalFrom]];
        }
        boolean quoted = token == Token.STRING;
        return JsText.unescape(src, literalFrom + (quoted ? 1 : 0), literalTo - (quoted ? 1 : 0), false);
    }

    /**
     * Where goja says the current name ends: its start plus the length of the decoded name in goja's own string
     * encoding, which is UTF-16 with a byte order mark as soon as one character is not ASCII.
     */
    protected final int nameEnd() throws JsSyntaxException {
        if (!literalEscaped && !literalUnicode) {
            return idx + literalTo - literalFrom;
        }
        String name = value();
        return idx + (literalUnicode ? 2 + 2 * name.length() : name.length());
    }

    private void read() throws JsSyntaxException {
        chrOffset = offset;
        if (offset >= src.length) {
            chr = EOF;
            return;
        }
        chr = src[offset++];
        if (chr < 0) {
            readMultiByte(chr & 0xFF);
        }
    }

    private void readMultiByte(int lead) throws JsSyntaxException {
        int size = lead >= 0xF0 ? 4 : lead >= 0xE0 ? 3 : 2;
        int smallest = size == 4 ? 0x10000 : size == 3 ? 0x800 : 0x80;
        int value = lead & 0x7F >> size;
        boolean valid = lead >= 0xC2 && lead <= 0xF4 && chrOffset + size <= src.length;
        for (int i = 1; valid && i < size; i++) {
            int next = src[chrOffset + i];
            valid = (next & 0xC0) == 0x80;
            value = value << 6 | next & 0x3F;
        }
        if (!valid || value < smallest || value > MAX_RUNE || value >= 0xD800 && value <= 0xDFFF) {
            chr = 0xFFFD;
            error("Invalid UTF-8 character");
            return;
        }
        chr = value;
        offset = chrOffset + size;
    }

    private int peekByte() {
        return offset < src.length ? src[offset] & 0xFF : EOF;
    }

    private Token scan() throws JsSyntaxException {
        implicitSemicolon = false;
        literalEscaped = false;
        literalUnicode = false;
        while (true) {
            skipWhiteSpace();
            idx = chrOffset;
            literalFrom = chrOffset;
            literalTo = chrOffset;
            if (isIdentifierStart(chr)) {
                return scanWord();
            }
            if (isDecimalDigit(chr)) {
                insertSemicolon = true;
                return scanNumber(false);
            }
            int first = chr;
            read();
            if (isLineTerminator(first)) {
                insertSemicolon = false;
                implicitSemicolon = true;
            } else if (first == '/' && chr == '/' || first == '#' && chrOffset == 1 && chr == '!') {
                skipSingleLineComment();
            } else if (first == '/' && chr == '*') {
                if (skipMultiLineComment()) {
                    insertSemicolon = false;
                    implicitSemicolon = true;
                }
            } else if (first == '#') {
                return scanPrivateName();
            } else {
                return scanPunctuator(first);
            }
        }
    }

    private Token scanWord() throws JsSyntaxException {
        if (!scanIdentifier()) {
            literalFrom = literalTo;
            insertSemicolon = false;
            return Token.ILLEGAL;
        }
        Token keyword = keyword();
        if (literalEscaped) {
            insertSemicolon = true;
            return keyword == null || isBindingName(keyword) ? Token.IDENTIFIER : Token.ESCAPED_RESERVED_WORD;
        }
        if (keyword == null) {
            insertSemicolon = true;
            return Token.IDENTIFIER;
        }
        switch (keyword) {
            case BOOLEAN, NULL, THIS, BREAK, THROW, YIELD, RETURN, CONTINUE, DEBUGGER -> insertSemicolon = true;
            case ASYNC -> {
                if (skipBlanksToLineTerminator()) {
                    insertSemicolon = true;
                    return Token.IDENTIFIER;
                }
            }
            default -> { }
        }
        return keyword;
    }

    private Token keyword() throws JsSyntaxException {
        if (literalEscaped) {
            return Token.keyword(JsText.unescape(src, literalFrom, literalTo, false));
        }
        return !literalUnicode && Token.mayBeKeyword(literalTo - literalFrom) ? Token.keyword(literal()) : null;
    }

    private Token scanPrivateName() throws JsSyntaxException {
        if (!scanIdentifier() || literalTo == literalFrom) {
            literalFrom = literalTo;
            insertSemicolon = false;
            return Token.ILLEGAL;
        }
        insertSemicolon = true;
        return Token.PRIVATE_IDENTIFIER;
    }

    /** Reads the characters of a name into the literal; false for an escape no name can hold. */
    private boolean scanIdentifier() throws JsSyntaxException {
        literalFrom = chrOffset;
        literalTo = chrOffset;
        while (isIdentifierPart(chr)) {
            int rune = chr;
            if (rune == '\\') {
                literalEscaped = true;
                boolean first = chrOffset == literalFrom;
                rune = scanIdentifierEscape();
                if (rune < 0 || rune == '\\' || !(first ? isIdentifierStart(rune) : isIdentifierPart(rune))) {
                    return false;
                }
            }
            literalUnicode |= rune >= 0x80;
            read();
        }
        literalTo = chrOffset;
        return true;
    }

    /** The character a backslash-u escape stands for, or -1. Leaves its last character current. */
    private int scanIdentifierEscape() throws JsSyntaxException {
        read();
        if (chr != 'u') {
            return -1;
        }
        int value = 0;
        if (peekByte() != '{') {
            for (int i = 0; i < 4; i++) {
                read();
                if (digitValue(chr) > 15) {
                    return -1;
                }
                value = value << 4 | digitValue(chr);
            }
            return value;
        }
        read();
        boolean empty = true;
        while (value <= MAX_RUNE) {
            read();
            if (chr == '}') {
                return empty ? -1 : value;
            }
            if (digitValue(chr) > 15) {
                return -1;
            }
            value = value << 4 | digitValue(chr);
            empty = false;
        }
        return -1;
    }

    private Token scanPunctuator(int first) throws JsSyntaxException {
        Token found = switch (first) {
            case EOF -> {
                if (insertSemicolon) {
                    implicitSemicolon = true;
                }
                yield Token.EOF;
            }
            case ':' -> Token.COLON;
            case ',' -> Token.COMMA;
            case ';' -> Token.SEMICOLON;
            case '(' -> Token.LEFT_PARENTHESIS;
            case ')' -> Token.RIGHT_PARENTHESIS;
            case '[' -> Token.LEFT_BRACKET;
            case ']' -> Token.RIGHT_BRACKET;
            case '{' -> Token.LEFT_BRACE;
            case '}' -> Token.RIGHT_BRACE;
            case '~' -> Token.BITWISE_NOT;
            case '`' -> Token.BACKTICK;
            case '.' -> scanDot();
            case '+' -> accept('+') ? Token.INCREMENT : assignOr(Token.PLUS);
            case '-' -> accept('-') ? Token.DECREMENT : assignOr(Token.MINUS);
            case '*' -> accept('*') ? assignOr(Token.EXPONENT) : assignOr(Token.MULTIPLY);
            case '/' -> accept('=') ? Token.QUOTIENT_ASSIGN : Token.SLASH;
            case '%' -> assignOr(Token.REMAINDER);
            case '^' -> assignOr(Token.EXCLUSIVE_OR);
            case '&' -> accept('&') ? assignOr(Token.LOGICAL_AND) : assignOr(Token.AND);
            case '|' -> accept('|') ? assignOr(Token.LOGICAL_OR) : assignOr(Token.OR);
            case '<' -> accept('<') ? assignOr(Token.SHIFT_LEFT) : accept('=') ? Token.LESS_OR_EQUAL : Token.LESS;
            case '>' -> scanGreater();
            case '=' -> scanEqual();
            case '!' -> !accept('=') ? Token.NOT : accept('=') ? Token.STRICT_NOT_EQUAL : Token.NOT_EQUAL;
            case '?' -> scanQuestion();
            case '"', '\'' -> scanString(first);
            default -> {
                error("Unexpected token ILLEGAL");
                yield Token.ILLEGAL;
            }
        };
        insertSemicolon = switch (found) {
            case RIGHT_PARENTHESIS, RIGHT_BRACKET, RIGHT_BRACE, INCREMENT, DECREMENT, SLASH, QUOTIENT_ASSIGN -> true;
            default -> first == '"' || first == '\'' || first == '.' && literalTo > literalFrom;
        };
        return found;
    }

    private boolean accept(char wanted) throws JsSyntaxException {
        if (chr != wanted) {
            return false;
        }
        read();
        return true;
    }

    private Token assignOr(Token operator) throws JsSyntaxException {
        return accept('=') ? Token.COMPOUND_ASSIGN : operator;
    }

    private Token scanDot() throws JsSyntaxException {
        if (isDecimalDigit(chr)) {
            return scanNumber(true);
        }
        if (!accept('.')) {
            return Token.PERIOD;
        }
        return accept('.') ? Token.ELLIPSIS : Token.ILLEGAL;
    }

    private Token scanGreater() throws JsSyntaxException {
        if (!accept('>')) {
            return accept('=') ? Token.GREATER_OR_EQUAL : Token.GREATER;
        }
        return accept('>') ? assignOr(Token.UNSIGNED_SHIFT_RIGHT) : assignOr(Token.SHIFT_RIGHT);
    }

    private Token scanEqual() throws JsSyntaxException {
        if (accept('>')) {
            return implicitSemicolon ? Token.ILLEGAL : Token.ARROW;
        }
        if (!accept('=')) {
            return Token.ASSIGN;
        }
        return accept('=') ? Token.STRICT_EQUAL : Token.EQUAL;
    }

    private Token scanQuestion() throws JsSyntaxException {
        if (chr == '.' && !isDecimalDigit(peekByte())) {
            read();
            return Token.QUESTION_DOT;
        }
        return accept('?') ? assignOr(Token.COALESCE) : Token.QUESTION_MARK;
    }

    // ---- white space and comments ---------------------------------------------------------------------------

    private void skipWhiteSpace() throws JsSyntaxException {
        while (true) {
            if (isLineTerminator(chr)) {
                if (chr == '\r' && peekByte() == '\n') {
                    read();
                }
                if (insertSemicolon) {
                    return;
                }
                read();
            } else if (isSpace()) {
                read();
            } else {
                return;
            }
        }
    }

    /** Skips to the next character that is not blank; true when it ends the line. */
    private boolean skipBlanksToLineTerminator() throws JsSyntaxException {
        while (isSpace()) {
            read();
        }
        if (chr == '\r' && peekByte() == '\n') {
            read();
        }
        return isLineTerminator(chr);
    }

    private boolean isSpace() {
        return JsText.isBlank(chr);
    }

    private void skipSingleLineComment() throws JsSyntaxException {
        while (chr != EOF) {
            read();
            if (isLineTerminator(chr)) {
                return;
            }
        }
    }

    private boolean skipMultiLineComment() throws JsSyntaxException {
        boolean hasLineTerminator = false;
        read();
        while (chr != EOF) {
            int current = chr;
            hasLineTerminator |= isLineTerminator(current);
            read();
            if (current == '*' && chr == '/') {
                read();
                return hasLineTerminator;
            }
        }
        error("Unexpected end of input");
        return hasLineTerminator;
    }

    // ---- literals -------------------------------------------------------------------------------------------

    private Token scanNumber(boolean afterPoint) throws JsSyntaxException {
        literalFrom = afterPoint ? chrOffset - 1 : chrOffset;
        boolean complete = scanDigits(afterPoint);
        literalTo = chrOffset;
        if (!complete) {
            return Token.ILLEGAL;
        }
        if (chr == 'n' || chr == 'N') {
            read();
            literalTo = chrOffset;
            return Token.NUMBER;
        }
        return isIdentifierStart(chr) || isDecimalDigit(chr) ? Token.ILLEGAL : Token.NUMBER;
    }

    private boolean scanDigits(boolean afterPoint) throws JsSyntaxException {
        if (!afterPoint) {
            if (chr == '0') {
                read();
                int base = switch (chr) {
                    case 'x', 'X' -> 16;
                    case 'o', 'O' -> 8;
                    case 'b', 'B' -> 2;
                    case '.', 'e', 'E' -> 10;
                    default -> 0;
                };
                if (base == 0) {
                    scanMantissa(8, false);
                    return true;
                }
                if (base != 10) {
                    read();
                    boolean hasDigits = digitValue(chr) < base;
                    if (hasDigits) {
                        scanMantissa(base, true);
                    }
                    return hasDigits;
                }
            } else {
                scanMantissa(10, true);
            }
            if (!accept('.')) {
                return scanExponent();
            }
        }
        scanMantissa(10, true);
        return scanExponent();
    }

    private boolean scanExponent() throws JsSyntaxException {
        if (chr != 'e' && chr != 'E') {
            return true;
        }
        read();
        if (chr == '-' || chr == '+') {
            read();
        }
        if (!isDecimalDigit(chr)) {
            return false;
        }
        scanMantissa(10, true);
        return true;
    }

    private void scanMantissa(int base, boolean allowSeparator) throws JsSyntaxException {
        while (digitValue(chr) < base || allowSeparator && chr == '_') {
            boolean separator = chr == '_';
            read();
            if (separator && digitValue(chr) >= base) {
                error("Only one underscore is allowed as numeric separator");
            }
        }
    }

    private Token scanString(int quote) throws JsSyntaxException {
        int from = chrOffset - 1;
        if (!scanQuoted(quote)) {
            return Token.ILLEGAL;
        }
        try {
            JsText.unescape(src, from + 1, chrOffset - 1, false);
        } catch (JsSyntaxException invalidEscape) {
            return Token.ILLEGAL;
        }
        literalFrom = from;
        literalTo = chrOffset;
        return Token.STRING;
    }

    /** Reads past the closing quote; false when the line or the file ends first. */
    private boolean scanQuoted(int quote) throws JsSyntaxException {
        while (chr != quote) {
            if (chr == '\n' || chr == '\r' || chr == EOF) {
                skipNewline();
                return false;
            }
            int current = chr;
            read();
            if (current == '\\') {
                skipEscaped();
            }
        }
        read();
        return true;
    }

    /** Skips the character after a backslash, so an escaped quote or backslash does not end the literal. */
    private void skipEscaped() throws JsSyntaxException {
        if (isLineTerminator(chr)) {
            skipNewline();
        } else {
            read();
        }
    }

    private void skipNewline() throws JsSyntaxException {
        if (chr == '\r') {
            read();
            if (chr != '\n') {
                return;
            }
        }
        read();
    }

    /**
     * Reads the rest of a regular expression whose opening slash, or {@code /=}, is the current token, and moves to the
     * token after it.
     *
     * @return where goja says the literal ends
     */
    protected final int scanRegExp() throws JsSyntaxException {
        scanRegExpBody();
        int end = chrOffset;
        boolean mayHaveFlags = !isLineTerminator(chr) && !isSpace();
        next();
        if (mayHaveFlags && token == Token.IDENTIFIER) {
            next();
            return chrOffset - 1;
        }
        return end;
    }

    private void scanRegExpBody() throws JsSyntaxException {
        boolean inClass = false;
        while (inClass || chr != '/') {
            if (isRegExpEnd(inClass)) {
                skipNewline();
                // goja reports a missing slash only outside a character class.
                if (!inClass) {
                    error("Invalid regular expression: missing /");
                }
                return;
            }
            int current = chr;
            read();
            if (current == '\\') {
                if (isRegExpEnd(inClass) || chr == 0x2028 || chr == 0x2029) {
                    skipNewline();
                    if (!inClass) {
                        error("Invalid regular expression: missing /");
                        return;
                    }
                } else {
                    read();
                }
            } else if (current == '[') {
                inClass = true;
            } else if (current == ']') {
                inClass = false;
            }
        }
        read();
    }

    private boolean isRegExpEnd(boolean inClass) {
        return chr == '\n' || chr == '\r' || chr == EOF || !inClass && (chr == 0x2028 || chr == 0x2029);
    }

    /**
     * Reads the characters of a template literal up to its closing backtick or the next substitution.
     *
     * @return whether the literal is complete
     */
    protected final boolean scanTemplateCharacters(boolean tagged) throws JsSyntaxException {
        int from = chrOffset;
        boolean escaped = false;
        while (true) {
            int current = chr;
            if (current == EOF) {
                error("Unexpected end of input");
                return true;
            }
            read();
            if (current == '\\') {
                escaped = true;
                skipEscaped();
            } else if (current == '`' || current == '$' && chr == '{') {
                boolean finished = current == '`';
                int to = chrOffset - 1;
                if (!finished) {
                    read();
                }
                if (escaped && !tagged) {
                    checkTemplate(from, to);
                }
                insertSemicolon = true;
                return finished;
            }
        }
    }

    private void checkTemplate(int from, int to) throws JsSyntaxException {
        try {
            JsText.unescape(src, from, to, true);
        } catch (JsSyntaxException invalidEscape) {
            error(invalidEscape.getMessage());
        }
    }
}
