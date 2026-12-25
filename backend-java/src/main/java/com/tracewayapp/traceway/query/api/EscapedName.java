package com.tracewayapp.traceway.query.api;

/**
 * Prometheus' value encoding, in which a client asks for a label whose name is not a classic one: {@code U__} and the name,
 * with {@code _<hex>_} for each other character and {@code __} for an underscore.
 */
public final class EscapedName {
    private static final String PREFIX = "U__";

    private EscapedName() {}

    /** The name as it was given when it is not a valid encoding. */
    public static String decode(String name) {
        if (!name.startsWith(PREFIX)) {
            return name;
        }
        StringBuilder out = new StringBuilder();
        int i = PREFIX.length();
        while (i < name.length()) {
            char c = name.charAt(i++);
            if (c != '_') {
                out.append(c);
                continue;
            }
            int end = name.indexOf('_', i);
            if (end < 0) {
                return name;
            }
            if (end == i) {
                out.append('_');
            } else {
                String code = name.substring(i, end);
                int character = code.matches("[0-9a-fA-F]{1,6}") ? Integer.parseInt(code, 16) : -1;
                if (!Character.isValidCodePoint(character) || character >= 0xD800 && character <= 0xDFFF) {
                    return name;
                }
                out.appendCodePoint(character);
            }
            i = end + 1;
        }
        return out.toString();
    }
}
