package com.tracewayapp.traceway.symbolication.sourcemap.js;

import java.nio.charset.StandardCharsets;

/** Character classes, escapes and numbers of the JavaScript lexical grammar. */
final class JsText {
    private static final int MAX_RUNE = 0x10FFFF;

    private JsText() {}

    static boolean isIdentifierStart(int chr) {
        return chr == '$' || chr == '_' || chr == '\\' || isLetter(chr) || chr >= 0x80 && isUnicodeStart(chr);
    }

    static boolean isIdentifierPart(int chr) {
        return chr == '$' || chr == '_' || chr == '\\' || isLetter(chr) || isDecimalDigit(chr)
                || chr >= 0x80 && isUnicodePart(chr);
    }

    static boolean isDecimalDigit(int chr) {
        return chr >= '0' && chr <= '9';
    }

    /** The value of a hexadecimal digit; 16, larger than any base, for anything else. */
    static int digitValue(int chr) {
        if (chr >= '0' && chr <= '9') {
            return chr - '0';
        }
        if (chr >= 'a' && chr <= 'f') {
            return chr - 'a' + 10;
        }
        return chr >= 'A' && chr <= 'F' ? chr - 'A' + 10 : 16;
    }

    static boolean isLineTerminator(int chr) {
        return chr == '\n' || chr == '\r' || chr == 0x2028 || chr == 0x2029;
    }

    /** White space that does not end a line. */
    static boolean isBlank(int chr) {
        return switch (chr) {
            case '\t', 0x0B, '\f', ' ', 0xA0, 0xFEFF, 0x85, 0x1680, 0x202F, 0x205F, 0x3000 -> true;
            default -> chr >= 0x2000 && chr <= 0x200A;
        };
    }

    private static boolean isLetter(int chr) {
        return chr >= 'a' && chr <= 'z' || chr >= 'A' && chr <= 'Z';
    }

    private static boolean isUnicodeStart(int chr) {
        // U+2E2F is a letter that Unicode keeps out of identifiers (Pattern_Syntax).
        return chr != 0x2E2F && (Character.isLetter(chr) || Character.getType(chr) == Character.LETTER_NUMBER
                || chr == 0x1885 || chr == 0x1886 || chr == 0x2118 || chr == 0x212E || chr == 0x309B || chr == 0x309C);
    }

    private static boolean isUnicodePart(int chr) {
        if (isUnicodeStart(chr) || chr == 0x200C || chr == 0x200D) {
            return true;
        }
        return switch (Character.getType(chr)) {
            case Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.DECIMAL_DIGIT_NUMBER -> true;
            case Character.CONNECTOR_PUNCTUATION -> chr != 0x203F && chr != 0x2040 && chr != 0x2054;
            default -> chr == 0xB7 || chr == 0x387 || chr >= 0x1369 && chr <= 0x1371 || chr == 0x19DA;
        };
    }

    /**
     * Decodes the escapes of an identifier or of a string literal without its quotes.
     *
     * @param template whether octal escapes are refused, as in template literals
     * @throws JsSyntaxException for an escape JavaScript refuses
     */
    static String unescape(byte[] src, int from, int to, boolean template) throws JsSyntaxException {
        StringBuilder out = new StringBuilder(to - from);
        int at = from;
        while (at < to) {
            int plain = at;
            while (at < to && src[at] != '\\') {
                at++;
            }
            out.append(new String(src, plain, at - plain, StandardCharsets.UTF_8));
            if (at < to) {
                at = unescapeOne(src, at + 1, to, template, out);
            }
        }
        return out.toString();
    }

    /** Reads the escape whose backslash precedes {@code at} and returns the offset after it. */
    private static int unescapeOne(byte[] src, int at, int to, boolean template, StringBuilder out)
            throws JsSyntaxException {
        if (at >= to) {
            throw new JsSyntaxException("unfinished escape");
        }
        int chr = src[at++];
        switch (chr) {
            case 'b' -> out.append('\b');
            case 'f' -> out.append('\f');
            case 'n' -> out.append('\n');
            case 'r' -> out.append('\r');
            case 't' -> out.append('\t');
            case 'v' -> out.append((char) 0x0B);
            case '\n' -> { }
            case '\r' -> {
                return at < to && src[at] == '\n' ? at + 1 : at;
            }
            case 'x' -> {
                return hex(src, at, to, 2, out);
            }
            case 'u' -> {
                return at < to && src[at] == '{' ? bracedCodePoint(src, at + 1, to, out) : hex(src, at, to, 4, out);
            }
            case '0', '1', '2', '3', '4', '5', '6', '7' -> {
                return octal(src, at - 1, to, template, out);
            }
            default -> {
                if (template && (chr == '8' || chr == '9')) {
                    throw new JsSyntaxException("\\8 and \\9 are not allowed in template strings.");
                } else if (chr >= 0) {
                    out.append((char) chr);
                } else if (!isLineSeparator(src, at - 1, to)) {
                    return copyRune(src, at - 1, to, out);
                } else {
                    return at + 2;
                }
            }
        }
        return at;
    }

    private static int copyRune(byte[] src, int at, int to, StringBuilder out) {
        int end = at + 1;
        while (end < to && (src[end] & 0xC0) == 0x80) {
            end++;
        }
        out.append(new String(src, at, end - at, StandardCharsets.UTF_8));
        return end;
    }

    private static boolean isLineSeparator(byte[] src, int at, int to) {
        return at + 2 < to && src[at] == (byte) 0xE2 && src[at + 1] == (byte) 0x80
                && (src[at + 2] == (byte) 0xA8 || src[at + 2] == (byte) 0xA9);
    }

    private static int hex(byte[] src, int at, int to, int digits, StringBuilder out) throws JsSyntaxException {
        if (to - at < digits) {
            throw new JsSyntaxException("invalid escape");
        }
        int value = 0;
        for (int i = 0; i < digits; i++) {
            int digit = digitValue(src[at + i]);
            if (digit > 15) {
                throw new JsSyntaxException("invalid escape");
            }
            value = value << 4 | digit;
        }
        out.append((char) value);
        return at + digits;
    }

    private static int bracedCodePoint(byte[] src, int at, int to, StringBuilder out) throws JsSyntaxException {
        int value = 0;
        for (int i = at; i < to; i++) {
            if (src[i] == '}' && i > at) {
                out.appendCodePoint(value);
                return i + 1;
            }
            int digit = digitValue(src[i]);
            value = value << 4 | digit;
            if (digit > 15 || value > MAX_RUNE) {
                break;
            }
        }
        throw new JsSyntaxException("invalid unicode escape");
    }

    private static int octal(byte[] src, int at, int to, boolean template, StringBuilder out) throws JsSyntaxException {
        int end = at + 1;
        while (end < to && end < at + 3 && src[end] >= '0' && src[end] <= '7') {
            end++;
        }
        boolean isNul = src[at] == '0' && end == at + 1;
        if (template && !isNul) {
            throw new JsSyntaxException("octal escape sequences are not allowed in this context");
        }
        int value = 0;
        for (int i = at; i < end; i++) {
            value = value << 3 | src[i] - '0';
        }
        out.append((char) value);
        return end;
    }

    /**
     * Whether a scanned number has a value: goja reads it with strconv, whose underscore, octal and range rules are
     * narrower than what the scanner lets through.
     */
    static boolean isNumber(String literal) {
        if (literal.endsWith("n")) {
            return isBigInt(literal.substring(0, literal.length() - 1));
        }
        int base = prefixBase(literal);
        if (base == 0) {
            return !literal.endsWith("N") && hasOnlySeparatingUnderscores(literal);
        }
        String digits = literal.substring(2);
        if (!isInteger(digits, base)) {
            return false;
        }
        return fitsLong(digits, base) || base == 16 && !digits.contains("_");
    }

    private static boolean fitsLong(String digits, int base) {
        int bitsPerDigit = Integer.numberOfTrailingZeros(base);
        long bits = 0;
        for (int i = 0; i < digits.length(); i++) {
            int digit = digits.charAt(i) == '_' ? 0 : digitValue(digits.charAt(i));
            if (bits > 0 && digits.charAt(i) != '_') {
                bits += bitsPerDigit;
            } else if (digit > 0) {
                bits = Integer.SIZE - Integer.numberOfLeadingZeros(digit);
            }
        }
        return bits < Long.SIZE;
    }

    private static boolean isBigInt(String literal) {
        int base = prefixBase(literal);
        if (base != 0) {
            return isInteger(literal.substring(2), base);
        }
        boolean legacyOctal = literal.length() > 1 && literal.charAt(0) == '0';
        return !legacyOctal && isInteger(literal, 10);
    }

    private static int prefixBase(String literal) {
        if (literal.length() < 3 || literal.charAt(0) != '0') {
            return 0;
        }
        return switch (literal.charAt(1)) {
            case 'x', 'X' -> 16;
            case 'o', 'O' -> 8;
            case 'b', 'B' -> 2;
            default -> 0;
        };
    }

    private static boolean isInteger(String digits, int base) {
        for (int i = 0; i < digits.length(); i++) {
            if (digits.charAt(i) != '_' && digitValue(digits.charAt(i)) >= base) {
                return false;
            }
        }
        return hasOnlySeparatingUnderscores(digits);
    }

    private static boolean hasOnlySeparatingUnderscores(String literal) {
        for (int i = 0; i < literal.length(); i++) {
            if (literal.charAt(i) == '_' && (i == 0 || i == literal.length() - 1
                    || digitValue(literal.charAt(i - 1)) > 15 || digitValue(literal.charAt(i + 1)) > 15)) {
                return false;
            }
        }
        return true;
    }
}
