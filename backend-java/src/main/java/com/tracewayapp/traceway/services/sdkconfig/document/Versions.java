package com.tracewayapp.traceway.services.sdkconfig.document;

import com.tracewayapp.traceway.util.Strings;
import java.util.OptionalInt;

/** Dotted numeric versions, compared part by part: 1.10 is above 1.9, and four-part browser versions work. */
final class Versions {
    private static final String[] COMPARATORS = {">=", "<=", "!=", "==", ">", "<", "="};

    private Versions() {}

    /** Whether a version holds every comparator of a constraint such as {@code >=2.1 <3}, the SDK's own grammar. */
    static boolean satisfies(String version, String constraint) {
        boolean any = false;
        for (String comparator : constraint.split("[ ,]+")) {
            if (comparator.isEmpty()) {
                continue;
            }
            any = true;
            String op = operator(comparator);
            OptionalInt order = compare(version, comparator.substring(op.length()));
            if (order.isEmpty() || !holds(op, order.getAsInt())) {
                return false;
            }
        }
        return any;
    }

    private static String operator(String comparator) {
        for (String op : COMPARATORS) {
            if (comparator.startsWith(op)) {
                return op;
            }
        }
        return "";
    }

    private static boolean holds(String op, int order) {
        return switch (op) {
            case ">=" -> order >= 0;
            case "<=" -> order <= 0;
            case ">" -> order > 0;
            case "<" -> order < 0;
            case "!=" -> order != 0;
            default -> order == 0;
        };
    }

    /** Empty when either side has no leading number. */
    static OptionalInt compare(String left, String right) {
        long[] a = parts(left);
        long[] b = parts(right);
        if (a == null || b == null) {
            return OptionalInt.empty();
        }
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int order = Long.compare(i < a.length ? a[i] : 0, i < b.length ? b[i] : 0);
            if (order != 0) {
                return OptionalInt.of(order);
            }
        }
        return OptionalInt.of(0);
    }

    private static long[] parts(String version) {
        String v = Strings.trimSpace(version);
        v = v.startsWith("v") ? v.substring(1) : v;
        int end = 0;
        while (end < v.length() && (v.charAt(end) == '.' || (v.charAt(end) >= '0' && v.charAt(end) <= '9'))) {
            end++;
        }
        String[] numbers = v.substring(0, end).replaceAll("^\\.+|\\.+$", "").split("\\.", -1);
        long[] parts = new long[numbers.length];
        try {
            for (int i = 0; i < numbers.length; i++) {
                parts[i] = Long.parseLong(numbers[i]);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return parts;
    }
}
