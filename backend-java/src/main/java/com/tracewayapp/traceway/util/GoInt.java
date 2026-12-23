package com.tracewayapp.traceway.util;

/** Go's {@code strconv.ParseInt} and {@code strconv.ParseUint} for 64 bits. */
public final class GoInt {
    /** Text that is no such number; the message is what {@code strconv.NumError} prints. */
    public static final class NumberException extends Exception {
        private NumberException(String function, String text, String problem) {
            super("strconv." + function + ": parsing " + GoQuote.quote(text) + ": " + problem);
        }
    }

    private GoInt() {}

    /** @param base 10 or 16, or 0 to read the base off a prefix ({@code 0x}, {@code 0o}, {@code 0b}, {@code 0}) */
    public static long parse(String text, int base) throws NumberException {
        String function = "ParseInt";
        boolean negative = text.startsWith("-");
        String digits = negative || text.startsWith("+") ? text.substring(1) : text;
        long value = magnitude(function, text, digits, base);
        // The magnitude is unsigned: only -2^63 may use the top bit.
        if (value < 0 && !(negative && value == Long.MIN_VALUE)) {
            throw new NumberException(function, text, "value out of range");
        }
        return negative ? -value : value;
    }

    /** The unsigned value, in the bits of a long. */
    public static long parseUnsigned(String text, int base) throws NumberException {
        return magnitude("ParseUint", text, text, base);
    }

    private static long magnitude(String function, String text, String digits, int base) throws NumberException {
        if (digits.isEmpty()) {
            throw new NumberException(function, text, "invalid syntax");
        }
        int radix = base;
        int start = 0;
        if (base == 0) {
            radix = prefixedRadix(digits);
            start = radix == 10 ? 0 : hasLetterPrefix(digits) ? 2 : 1;
        }
        long value = 0;
        boolean underscores = false;
        for (int i = start; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c == '_' && base == 0) {
                underscores = true;
                continue;
            }
            int digit = c < 0x80 ? Character.digit(c, 36) : -1;
            if (digit < 0 || digit >= radix) {
                throw new NumberException(function, text, "invalid syntax");
            }
            if (Long.compareUnsigned(value, Long.divideUnsigned(-1L, radix)) > 0
                    || Long.compareUnsigned(value * radix + digit, value * radix) < 0) {
                throw new NumberException(function, text, "value out of range");
            }
            value = value * radix + digit;
        }
        if (underscores && !underscoresSeparateDigits(digits)) {
            throw new NumberException(function, text, "invalid syntax");
        }
        return value;
    }

    private static int prefixedRadix(String digits) {
        if (digits.charAt(0) != '0') {
            return 10;
        }
        if (digits.length() < 3) {
            return 8;
        }
        return switch (digits.charAt(1)) {
            case 'b', 'B' -> 2;
            case 'x', 'X' -> 16;
            default -> 8;
        };
    }

    private static boolean hasLetterPrefix(String digits) {
        return digits.length() >= 3 && "bBoOxX".indexOf(digits.charAt(1)) >= 0;
    }

    /** An underscore stands between two digits, or between the prefix and a digit. */
    private static boolean underscoresSeparateDigits(String digits) {
        int start = hasLetterPrefix(digits) ? 2 : 0;
        boolean afterDigit = start == 2;
        for (int i = start; i < digits.length(); i++) {
            boolean underscore = digits.charAt(i) == '_';
            if (underscore && !afterDigit) {
                return false;
            }
            afterDigit = !underscore;
        }
        return afterDigit;
    }
}
