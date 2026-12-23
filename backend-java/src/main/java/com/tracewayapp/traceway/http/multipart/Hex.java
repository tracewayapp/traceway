package com.tracewayapp.traceway.http.multipart;

final class Hex {
    private Hex() {}

    /** The byte that two hex digits spell, -1 when there are none. */
    static int pair(byte[] text, int at) {
        if (at + 2 > text.length) {
            return -1;
        }
        int high = digit(text[at]);
        int low = digit(text[at + 1]);
        return high < 0 || low < 0 ? -1 : high << 4 | low;
    }

    /** Not {@link Character#digit}, which takes digits of other scripts too. */
    private static int digit(byte c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        int letter = c | 0x20;
        return letter >= 'a' && letter <= 'f' ? letter - 'a' + 10 : -1;
    }
}
