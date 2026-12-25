package com.tracewayapp.traceway.services.profiling.pprof;

import java.nio.charset.StandardCharsets;

/** The lines of a text profile, as Go's {@code bufio.Scanner} gives them. */
final class Scanner {
    /** A line this long, with its line feed, no longer fits the scanner's buffer. */
    private static final int MAX_LINE = 64 << 10;

    private final byte[] data;
    private int position;
    private String line = "";

    Scanner(byte[] data) {
        this(data, 0);
    }

    Scanner(byte[] data, int start) {
        this.data = data;
        this.position = start;
    }

    /** Moves to the next line. Returns false at the end, where {@link #line} is empty. */
    boolean next() throws PprofException {
        line = "";
        if (position >= data.length) {
            return false;
        }
        int end = position;
        while (end < data.length && data[end] != '\n') {
            end++;
            if (end - position == MAX_LINE) {
                throw new PprofException("bufio.Scanner: token too long");
            }
        }
        int length = end - position;
        if (length > 0 && data[end - 1] == '\r') {
            length--;
        }
        line = new String(data, position, length, StandardCharsets.UTF_8);
        position = end + 1;
        return true;
    }

    String line() {
        return line;
    }

    /** Reads the rest: the memory map says nothing about functions, but its lines have to be readable. */
    void skipRest() throws PprofException {
        boolean more = true;
        while (more) {
            more = next();
        }
    }
}
