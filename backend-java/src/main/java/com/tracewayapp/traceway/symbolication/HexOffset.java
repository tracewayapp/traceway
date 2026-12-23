package com.tracewayapp.traceway.symbolication;

/** An offset written in hex digits. */
public final class HexOffset {
    private HexOffset() {}

    /** The number, unsigned; the largest one for a text that does not fit, as Go's {@code ParseUint} returns it. */
    public static long parse(String digits) {
        try {
            return Long.parseUnsignedLong(digits, 16);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
