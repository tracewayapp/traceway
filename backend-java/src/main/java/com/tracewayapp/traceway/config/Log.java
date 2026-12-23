package com.tracewayapp.traceway.config;

import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * {@code config.Logf} / {@code config.Logln}: lines on stdout in Go's {@code log} format,
 * {@code 2006/01/02 15:04:05 [tracewaybackend] message}.
 */
public final class Log {
    private Log() {}

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss");
    private static volatile boolean enabled = true;
    private static final PrintStream OUT = System.out;

    public static void setEnabled(boolean on) {
        enabled = on;
    }

    /** {@code config.Logf}. */
    public static void logf(String format, Object... args) {
        line(args.length == 0 ? format : String.format(format, args));
    }

    /**
     * {@code config.LogfLocal}: stdout only, never exported to self-monitoring. Use it for any line that carries a
     * secret (a reset or invitation link, a token).
     */
    public static void local(String format, Object... args) {
        line(args.length == 0 ? format : String.format(format, args));
    }

    /** A warning line ({@code WARNING: ...}). */
    public static void warn(String format, Object... args) {
        line("WARNING: " + (args.length == 0 ? format : String.format(format, args)));
    }

    public static void error(String message, Throwable t) {
        StringWriter sw = new StringWriter();
        if (t != null) {
            t.printStackTrace(new PrintWriter(sw));
        }
        line("ERROR: " + message + (t == null ? "" : ": " + t + "\n" + sw));
    }

    private static void line(String msg) {
        if (!enabled) {
            return;
        }
        String text = LocalDateTime.now().format(STAMP) + " [tracewaybackend] " + msg;
        synchronized (OUT) {
            OUT.println(text);
            OUT.flush();
        }
    }
}
