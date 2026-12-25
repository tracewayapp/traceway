package com.tracewayapp.traceway.symbolicator.sourcemap.js;

import com.tracewayapp.traceway.symbolicator.sourcemap.js.Nesting.Arrow;
import com.tracewayapp.traceway.symbolicator.sourcemap.js.Nesting.Pending;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Finds where each function and class of a script starts, ends and is named, without a syntax tree: anyone can upload a script
 * that nests deeper than a parser's stack.
 *
 * <p>The Go and the Rust server have the same scan ({@code scopes/scan.go}, {@code scopes.rs}). Change them together, as an
 * index one of them wrote is read by the others.
 */
final class FunctionScanner {
    /** Far deeper than bundles nest. */
    static final int MAX_DEPTH = 10_000;
    private static final int LONGEST_KEYWORD = "instanceof".length();

    private final byte[] src;
    private int at;
    private final FunctionRanges found = new FunctionRanges();
    private final List<Nesting> open = new ArrayList<>(List.of(Nesting.statements()));
    private Token previous = Token.START;
    private int previousStart;
    private int previousEnd;
    /** Where an arrow function begins if the next token is its arrow. */
    private int parameters;
    /** An {@code async} that may belong to the token after it, and whether it began a statement. */
    private boolean afterAsync;
    private int asyncStart;
    private boolean asyncStatement;
    /** A {@code function} whose name or parameters have not come yet. */
    private @Nullable Pending function;
    /** A {@code class} whose name has not come yet. */
    private int unnamedClass = FunctionRanges.NONE;
    /** How many functions and classes have not ended yet. */
    private int unfinished;
    private boolean refused;
    /** Every escape without an end would search the rest of the script for it. */
    private boolean braceLeft = true;

    private FunctionScanner(byte[] src) {
        this.src = src;
    }

    /**
     * The functions and classes in the order they start.
     *
     * @param src valid UTF-8
     * @return null when brackets do not match or nest too deep, or when a literal, a comment, a bracket or a function never ends
     */
    static @Nullable FunctionRanges scan(byte[] src) {
        FunctionScanner scanner = new FunctionScanner(src);
        if (scanner.startsWith("#!")) {
            scanner.skipLine();
        }
        scanner.run();
        // An arrow function is found at its arrow, after the functions among its parameters.
        return scanner.refused ? null : scanner.found.sorted();
    }

    private void run() {
        while (true) {
            boolean newline = skipBlanks();
            refused |= open.size() + unfinished > MAX_DEPTH;
            if (refused || at >= src.length) {
                break;
            }
            int start = at;
            Nesting inside = inside();
            if (newline && (inside.kind == Nesting.Kind.BLOCK || inside.kind == Nesting.Kind.CLASS)
                    && previous.endsExpression() && statementEndsBefore(peek(0))) {
                endArrows(0);
                inside.ternaries = 0;
                inside.inKey = inside.kind == Nesting.Kind.CLASS;
            }
            boolean isAsync = afterAsync && !newline;
            afterAsync = false;
            previous = token(start, newline, isAsync);
            previousStart = start;
            previousEnd = at;
        }
        endArrows(0);
        refused |= open.size() > 1 || unfinished > 0;
    }

    /** Whether the line break before this token ends the statement it follows. */
    private boolean statementEndsBefore(int chr) {
        return switch (chr) {
            case '"', '\'', '{', '}', '!', '~', '@' -> peek(1) != '=';
            case '+', '-' -> peek(1) == chr;
            default -> isWord(chr) && switch (keyword(at, wordEnd())) {
                case "in", "instanceof" -> false;
                default -> true;
            };
        };
    }

    private Token token(int start, boolean newline, boolean isAsync) {
        int chr = peek(0);
        if (chr == '"' || chr == '\'') {
            skipString(chr);
            return Token.VALUE;
        }
        if (chr == '`') {
            at++;
            return template();
        }
        if (isDigit(chr) || chr == '.' && isDigit(peek(1))) {
            skipNumber();
            return Token.VALUE;
        }
        if (startsWith("...")) {
            at += 3;
            if (inside().kind == Nesting.Kind.OBJECT) {
                inside().inKey = false;
            }
            return Token.PUNCTUATION;
        }
        if (chr == '.') {
            at++;
            return Token.DOT;
        }
        if (chr == '/' && previous.regexFollows()) {
            skipRegex();
            return Token.VALUE;
        }
        return isWord(chr) ? word(start, newline, isAsync) : punctuation(chr, start, newline, isAsync);
    }

    // ---- words ----------------------------------------------------------------------------------------------

    private Token word(int start, boolean newline, boolean isAsync) {
        at = wordEnd();
        String word = keyword(start, at);
        boolean isMember = follows(Token.Kind.DOT);
        if (isMember || inside().inKey || follows(Token.Kind.WORD) && keyword(previousStart, previousEnd).equals("as")) {
            return word.equals("static") && inside().inKey && !isMember ? Token.CLAUSE : Token.WORD;
        }
        if (function != null) {
            found.nameAt(function.scope(), start);
            return Token.WORD;
        }
        int named = unnamedClass;
        unnamedClass = FunctionRanges.NONE;
        if (named != FunctionRanges.NONE && !word.equals("extends")) {
            found.nameAt(named, start);
            return Token.WORD;
        }
        parameters = start;
        return switch (word) {
            case "function" -> {
                function = new Pending(begin(isAsync ? asyncStart : start), isAsync ? asyncStatement : beginsStatement(newline));
                yield Token.WORD;
            }
            case "class" -> {
                unnamedClass = begin(start);
                inside().classes.add(new Pending(unnamedClass, beginsStatement(newline)));
                yield Token.WORD;
            }
            case "async" -> {
                afterAsync = true;
                asyncStart = start;
                asyncStatement = beginsStatement(newline);
                yield Token.WORD;
            }
            case "return", "typeof", "instanceof", "in", "new", "delete", "void", "throw", "case", "yield", "extends" ->
                    Token.OPERATOR;
            case "await" -> follows(Token.Kind.CONTROL) ? Token.CONTROL : Token.OPERATOR;
            case "else", "do", "try", "finally", "export" -> Token.CLAUSE;
            case "default" -> Token.DEFAULT;
            case "if", "for", "while", "with", "switch", "catch" -> Token.CONTROL;
            default -> {
                if (word.equals("of") && inside().kind == Nesting.Kind.CONTROL) {
                    yield Token.OPERATOR;
                }
                if (isAsync) {
                    parameters = asyncStart;
                }
                yield Token.WORD;
            }
        };
    }

    private boolean follows(Token.Kind kind) {
        return previous.kind() == kind;
    }

    private boolean beginsStatement(boolean newline) {
        return inside().kind == Nesting.Kind.BLOCK
                && (previous.statementFollows() || newline && previous.endsExpression());
    }

    // ---- punctuation ----------------------------------------------------------------------------------------

    private Token punctuation(int chr, int start, boolean newline, boolean isAsync) {
        at++;
        Nesting inside = inside();
        switch (chr) {
            case '(' -> {
                open.add(parenthesis(start, isAsync));
                return Token.PUNCTUATION;
            }
            case '[' -> {
                open.add(Nesting.of(Nesting.Kind.BRACKET));
                return Token.PUNCTUATION;
            }
            case '{' -> {
                Nesting brace = brace(newline);
                open.add(brace);
                return brace.kind == Nesting.Kind.BLOCK ? Token.BREAK : Token.PUNCTUATION;
            }
            case ')', ']', '}' -> {
                return close(chr);
            }
            case ',' -> {
                endArrows(0);
                inside.ternaries = 0;
                inside.inKey = inside.kind == Nesting.Kind.OBJECT;
            }
            case ';' -> {
                endArrows(0);
                inside.ternaries = 0;
                inside.classes.clear();
                inside.inKey = inside.kind == Nesting.Kind.CLASS;
                return Token.BREAK;
            }
            case '=' -> {
                if (peek(0) == '>') {
                    at++;
                    inside.arrows.add(new Arrow(begin(parameters), inside.ternaries));
                    return Token.ARROW;
                }
                inside.inKey = false;
            }
            case '?' -> {
                if (peek(0) == '.' && !isDigit(peek(1))) {
                    at++;
                    return Token.DOT;
                }
                if (peek(0) == '?') {
                    at++;
                } else {
                    inside.ternaries++;
                }
            }
            case ':' -> {
                if (inside.inKey) {
                    inside.inKey = false;
                    return Token.PUNCTUATION;
                }
                endArrows(inside.ternaries);
                if (inside.ternaries == 0) {
                    return Token.LABEL;
                }
                inside.ternaries--;
            }
            case '+', '-' -> {
                if (peek(0) == chr) {
                    at++;
                    return previous.endsExpression() && !newline ? Token.SUFFIX : Token.PUNCTUATION;
                }
            }
            default -> { }
        }
        return Token.PUNCTUATION;
    }

    private Nesting parenthesis(int start, boolean isAsync) {
        if (function != null) {
            Pending named = function;
            function = null;
            return Nesting.parameters(start, named.scope(), named.statement());
        }
        if (inside().inKey) {
            inside().inKey = false;
            return Nesting.parameters(start, begin(start), false);
        }
        return follows(Token.Kind.CONTROL) ? Nesting.parentheses(Nesting.Kind.CONTROL, start)
                : Nesting.parentheses(Nesting.Kind.PARENTHESIS, isAsync ? asyncStart : start);
    }

    /** What the brace that was just read opens. */
    private Nesting brace(boolean newline) {
        if (follows(Token.Kind.CLOSE_PARAMETERS)) {
            return Nesting.body(Nesting.Kind.BLOCK, previous.scope(), previous.statement());
        }
        if (follows(Token.Kind.ARROW)) {
            return Nesting.body(Nesting.Kind.BLOCK, inside().arrows.removeLast().scope(), true);
        }
        boolean isUnnamed = unnamedClass != FunctionRanges.NONE;
        unnamedClass = FunctionRanges.NONE;
        if (!inside().classes.isEmpty() && (isUnnamed || previous.endsExpression())) {
            Pending body = inside().classes.removeLast();
            return Nesting.body(Nesting.Kind.CLASS, body.scope(), body.statement());
        }
        return previous.blockFollows(newline) ? Nesting.statements() : Nesting.of(Nesting.Kind.OBJECT);
    }

    private Token close(int chr) {
        endArrows(0);
        Nesting closed = inside();
        if (open.size() == 1 || chr != closed.kind.closer) {
            refused = true;
            return Token.closeBrace(true);
        }
        open.removeLast();
        return switch (closed.kind) {
            case PARENTHESIS -> {
                parameters = closed.start;
                yield Token.CLOSE;
            }
            case CONTROL -> {
                parameters = closed.start;
                yield Token.CLOSE_CONTROL;
            }
            case PARAMETERS -> {
                parameters = closed.start;
                yield Token.closeParameters(closed.scope, closed.statement);
            }
            case BRACKET -> Token.SUFFIX;
            case OBJECT -> Token.closeBrace(false);
            case TEMPLATE -> template();
            case CLASS -> {
                end(closed.scope, at);
                yield Token.closeBrace(closed.statement);
            }
            case BLOCK -> {
                boolean isFunction = closed.scope != FunctionRanges.NONE;
                if (isFunction) {
                    end(closed.scope, at);
                }
                Nesting outer = inside();
                if (outer.kind == Nesting.Kind.CLASS) {
                    // The body of a member is followed by the name of the next one.
                    outer.inKey = outer.arrows.isEmpty() && outer.inKey || !isFunction || !closed.statement;
                }
                yield Token.closeBrace(closed.statement);
            }
        };
    }

    // ---- functions ------------------------------------------------------------------------------------------

    private Nesting inside() {
        return open.getLast();
    }

    private int begin(int start) {
        unfinished++;
        return found.add(start, src.length, start);
    }

    private void end(int scope, int end) {
        found.endAt(scope, end);
        unfinished--;
    }

    /** Ends the arrow functions that began here with at least this many conditional expressions open. */
    private void endArrows(int ternaries) {
        List<Arrow> arrows = inside().arrows;
        while (!arrows.isEmpty() && arrows.getLast().ternaries() >= ternaries) {
            end(arrows.removeLast().scope(), previousEnd);
        }
    }

    // ---- characters -----------------------------------------------------------------------------------------

    /** The byte so many after the current one, 0 behind the end. */
    private int peek(int ahead) {
        return byteAt(at + ahead);
    }

    private int byteAt(int index) {
        return index < src.length ? src[index] & 0xFF : 0;
    }

    private boolean startsWith(String ascii) {
        for (int i = 0; i < ascii.length(); i++) {
            if (peek(i) != ascii.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDigit(int chr) {
        return chr >= '0' && chr <= '9';
    }

    private static boolean isLetter(int chr) {
        return chr >= 'a' && chr <= 'z' || chr >= 'A' && chr <= 'Z';
    }

    private static boolean isWord(int chr) {
        return isLetter(chr) || isDigit(chr) || chr == '_' || chr == '$' || chr == '\\' || chr == '#' || chr >= 0x80;
    }

    private static boolean isLineEnd(int chr) {
        return chr == '\n' || chr == '\r';
    }

    /** U+2028 or U+2029, which take three bytes. */
    private boolean isLineSeparator(int index) {
        return byteAt(index) == 0xE2 && byteAt(index + 1) == 0x80 && (byteAt(index + 2) & 0xFE) == 0xA8;
    }

    private boolean isNoBreakSpace(int index) {
        return byteAt(index) == 0xC2 && byteAt(index + 1) == 0xA0;
    }

    private boolean isByteOrderMark(int index) {
        return byteAt(index) == 0xEF && byteAt(index + 1) == 0xBB && byteAt(index + 2) == 0xBF;
    }

    /** The word if it can be a keyword, otherwise "". */
    private String keyword(int from, int to) {
        return to - from > LONGEST_KEYWORD ? "" : new String(src, from, to - from, StandardCharsets.ISO_8859_1);
    }

    private int wordEnd() {
        int end = at + 1;
        if (peek(0) == '\\') {
            end = escapeEnd(at);
        }
        while (isWord(byteAt(end)) && !isLineSeparator(end) && !isNoBreakSpace(end) && !isByteOrderMark(end)) {
            end = byteAt(end) == '\\' ? escapeEnd(end) : end + 1;
        }
        return end;
    }

    /** Behind the <code>\\u{...}</code> that starts here, or behind the backslash of any other escape. */
    private int escapeEnd(int start) {
        if (braceLeft && byteAt(start + 1) == 'u' && byteAt(start + 2) == '{') {
            for (int i = start; i < src.length; i++) {
                if (src[i] == '}') {
                    return i + 1;
                }
            }
            braceLeft = false;
        }
        return start + 1;
    }

    private void skipLine() {
        while (at < src.length && !isLineEnd(src[at])) {
            at++;
        }
    }

    /** Skips blanks and comments; whether a line ended among them. */
    private boolean skipBlanks() {
        boolean newline = false;
        while (true) {
            int chr = peek(0);
            if (chr == ' ' || chr == '\t' || chr == 0x0B || chr == '\f') {
                at++;
            } else if (isLineEnd(chr)) {
                newline = true;
                at++;
            } else if (chr == '/' && peek(1) == '/') {
                skipLine();
            } else if (chr == '/' && peek(1) == '*') {
                newline |= skipComment();
            } else if (isNoBreakSpace(at)) {
                at += 2;
            } else if (isLineSeparator(at)) {
                newline = true;
                at += 3;
            } else if (isByteOrderMark(at)) {
                at += 3;
            } else {
                return newline;
            }
        }
    }

    private boolean skipComment() {
        boolean newline = false;
        for (at += 2; at < src.length; at++) {
            if (startsWith("*/")) {
                at += 2;
                return newline;
            }
            newline |= src[at] == '\n';
        }
        refused = true;
        return newline;
    }

    private void skipString(int quote) {
        for (at++; at < src.length; at++) {
            int chr = src[at];
            if (chr == '\\') {
                at += startsWith("\\\r\n") ? 2 : 1;
            } else if (isLineEnd(chr)) {
                break;
            } else if (chr == quote) {
                at++;
                return;
            }
        }
        refused = true;
    }

    private void skipRegex() {
        boolean inClass = false;
        for (at++; at < src.length && !isLineEnd(src[at]); at++) {
            switch (src[at]) {
                case '\\' -> at++;
                case '[' -> inClass = true;
                case ']' -> inClass = false;
                case '/' -> {
                    if (!inClass) {
                        do {
                            at++;
                        } while (isWord(peek(0)));
                        return;
                    }
                }
                default -> { }
            }
        }
        refused = true;
    }

    /** Reads a template literal up to its end or its next expression. */
    private Token template() {
        for (; at < src.length; at++) {
            int chr = src[at];
            if (chr == '\\') {
                at++;
            } else if (chr == '`') {
                at++;
                return Token.VALUE;
            } else if (startsWith("${")) {
                at += 2;
                open.add(Nesting.of(Nesting.Kind.TEMPLATE));
                return Token.PUNCTUATION;
            }
        }
        refused = true;
        return Token.VALUE;
    }

    private void skipNumber() {
        boolean isHex = peek(0) == '0' && (peek(1) == 'x' || peek(1) == 'X');
        int next;
        do {
            boolean isExponent = !isHex && (peek(0) == 'e' || peek(0) == 'E');
            at++;
            if (isExponent && (peek(0) == '+' || peek(0) == '-')) {
                at++;
            }
            next = peek(0);
        } while (isLetter(next) || isDigit(next) || next == '_' || next == '.');
    }
}
