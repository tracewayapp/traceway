package com.tracewayapp.traceway.config;

import com.tracewayapp.traceway.monitoring.Monitoring;
import io.opentelemetry.api.logs.Severity;

import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;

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

    /** {@code config.Logf}: stdout, and self-monitoring as a record linked to the current request or task. */
    public static void logf(String format, Object... args) {
        exported(format(format, args), Map.of());
    }

    /**
     * {@code config.LogEvent}: {@link #logf} for a line an operator filters by. The fields become attributes of the
     * exported record; the message must still read on its own, since stdout has no fields.
     */
    public static void event(Map<String, String> fields, String format, Object... args) {
        exported(format(format, args), fields);
    }

    /**
     * {@code config.LogfLocal}: stdout only, never exported to self-monitoring. Use it for any line that carries a
     * secret (a reset or invitation link, a token).
     */
    public static void local(String format, Object... args) {
        line(format(format, args));
    }

    /** A warning line ({@code WARNING: ...}). */
    public static void warn(String format, Object... args) {
        logf("WARNING: " + format, args);
    }

    /**
     * A failure the server carries on from ({@code traceway.CaptureException}): on stdout, and in self-monitoring as an
     * issue of its own.
     *
     * @param t null when there is no exception behind the failure
     */
    public static void error(String message, Throwable t) {
        localError(message, t);
        if (t == null) {
            Monitoring.captureException(new IllegalStateException(message));
        } else {
            Monitoring.captureException(message, t);
        }
    }

    /** As {@link #error}, but on the current task or request, marking it failed ({@code CaptureExceptionContext}). */
    public static void errorOnSpan(String message, Throwable t) {
        localError(message, t);
        if (t == null) {
            Monitoring.captureOnSpan(new IllegalStateException(message));
        } else {
            Monitoring.captureOnSpan(message, t);
        }
    }

    /** A failure on stdout only, for one that self-monitoring already records on its request. */
    public static void localError(String message, Throwable t) {
        if (t == null) {
            line("ERROR: " + message);
            return;
        }
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        line("ERROR: " + message + ": " + t + "\n" + sw);
    }

    private static String format(String format, Object... args) {
        return args.length == 0 ? format : String.format(format, args);
    }

    private static void exported(String message, Map<String, String> fields) {
        line(message);
        Monitoring.log(severityOf(message), message, fields);
    }

    private static Severity severityOf(String message) {
        String upper = message.toUpperCase(Locale.ROOT);
        if (upper.startsWith("ERROR") || upper.startsWith("FATAL") || upper.startsWith("FAILED")) {
            return Severity.ERROR;
        }
        return upper.startsWith("WARN") ? Severity.WARN : Severity.INFO;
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
