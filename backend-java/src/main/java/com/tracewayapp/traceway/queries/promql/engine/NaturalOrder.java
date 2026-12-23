package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.text.GoStrings;

/** Compares strings by their runs of digits and non-digits, so that {@code node10} follows {@code node9}. */
final class NaturalOrder {
    private NaturalOrder() {}

    static boolean precedes(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length()) {
            if (j >= b.length()) {
                return false;
            }
            int endA = chunkEnd(a, i);
            int endB = chunkEnd(b, j);
            String chunkA = a.substring(i, endA);
            String chunkB = b.substring(j, endB);
            Long numberA = number(chunkA);
            Long numberB = number(chunkB);
            if (numberA != null && numberB != null) {
                if (!numberA.equals(numberB)) {
                    return numberA < numberB;
                }
            } else if (!chunkA.equals(chunkB)) {
                return GoStrings.compare(chunkA, chunkB) < 0;
            }
            if (endA == a.length()) {
                return true;
            }
            if (endB == b.length()) {
                return false;
            }
            i = endA;
            j = endB;
        }
        return false;
    }

    private static int chunkEnd(String s, int from) {
        boolean digits = isDigit(s.charAt(from));
        int end = from + 1;
        while (end < s.length() && isDigit(s.charAt(end)) == digits) {
            end++;
        }
        return end;
    }

    private static Long number(String chunk) {
        if (!isDigit(chunk.charAt(0))) {
            return null;
        }
        try {
            return Long.parseLong(chunk);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }
}
