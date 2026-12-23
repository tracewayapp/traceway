package com.tracewayapp.traceway.symbolication;

import com.tracewayapp.traceway.util.GoStrings;

import java.util.List;

/** Writes the resolved frames of a Dart or iOS stack trace under the error text that came before them. */
public final class NativeStack {
    private static final int MAX_FRAMES = 50;

    private final StringBuilder out = new StringBuilder();
    private int frames;

    /** @param rawTrace the trace as it was received; what precedes its {@code ***} header is kept */
    public NativeStack(String rawTrace) {
        String error = error(rawTrace);
        if (!error.isEmpty()) {
            out.append(error).append('\n');
        }
    }

    private static String error(String rawTrace) {
        int start = 0;
        while (start <= rawTrace.length()) {
            int end = rawTrace.indexOf('\n', start);
            String line = rawTrace.substring(start, end < 0 ? rawTrace.length() : end);
            if (GoStrings.trimSpace(line).startsWith("***")) {
                return GoStrings.trimRight(rawTrace.substring(0, start), '\n');
            }
            start = end < 0 ? rawTrace.length() + 1 : end + 1;
        }
        return GoStrings.trimRight(rawTrace, '\n');
    }

    public boolean isFull() {
        return frames >= MAX_FRAMES;
    }

    /**
     * Adds a frame of the trace.
     *
     * @param resolved the functions at the frame, innermost first
     * @param unresolved what to show when there are none
     */
    public void add(List<Frame> resolved, String unresolved) {
        if (resolved.isEmpty()) {
            append(unresolved);
        }
        for (Frame frame : resolved) {
            append(frame.function() + " (" + location(frame) + ")");
        }
    }

    private void append(String frame) {
        if (!isFull()) {
            out.append('#').append(frames++).append("  ").append(frame).append('\n');
        }
    }

    private static String location(Frame frame) {
        if (frame.line() <= 0) {
            return frame.file();
        }
        String line = frame.file() + ":" + frame.line();
        return frame.column() <= 0 ? line : line + ":" + frame.column();
    }

    @Override
    public String toString() {
        return GoStrings.trimRight(out.toString(), '\n');
    }
}
