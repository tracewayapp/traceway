package com.tracewayapp.traceway.config;

import com.tracewayapp.traceway.monitoring.Monitoring;
import io.opentelemetry.api.logs.Severity;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The log of the server. A line goes to the project the server reports itself to as well, linked to the current request or
 * task, unless the method says otherwise.
 */
public final class Log {
    private static final String NAME = "tracewaybackend";

    private static volatile boolean enabled = true;

    private Log() {}

    /** Resolved with the first line, so that {@link #configure} comes before it. */
    private static final class Output {
        static final Logger LOGGER = LoggerFactory.getLogger(NAME);
    }

    /**
     * Sets up logging for a process of our own, where the first lines come before Spring would do it. Inside another
     * application that is up to the application.
     */
    public static void configure() {
        String property = "logback.configurationFile";
        System.setProperty(property, "logback-spring.xml");
        LoggerFactory.getLogger(NAME);
        System.clearProperty(property);
    }

    public static void setEnabled(boolean on) {
        enabled = on;
    }

    public static void info(String format, Object... args) {
        write(Severity.INFO, Map.of(), format(format, args));
    }

    /**
     * A line that an operator filters by. The fields are attributes of the reported record only, so the line has to say it all
     * by itself.
     */
    public static void event(Map<String, String> fields, String format, Object... args) {
        write(Severity.INFO, fields, format(format, args));
    }

    public static void warn(String format, Object... args) {
        write(Severity.WARN, Map.of(), "WARNING: " + format(format, args));
    }

    /** Something that did not work, but is no fault of the server: no issue comes of it. */
    public static void failure(String format, Object... args) {
        write(Severity.ERROR, Map.of(), format(format, args));
    }

    /** Is not reported anywhere: for lines with a secret in them, such as an invitation link or a token. */
    public static void local(String format, Object... args) {
        if (enabled) {
            Output.LOGGER.info(format(format, args));
        }
    }

    /**
     * A failure the server carries on from. It becomes an issue of its own.
     *
     * @param error null when there is no exception behind the failure
     */
    public static void error(String message, @Nullable Throwable error) {
        localError(message, error);
        if (error == null) {
            Monitoring.captureException(new IllegalStateException(message));
        } else {
            Monitoring.captureException(message, error);
        }
    }

    /** As {@link #error}, and marks the current task or request as failed. */
    public static void errorOnSpan(String message, @Nullable Throwable error) {
        localError(message, error);
        if (error == null) {
            Monitoring.captureOnSpan(new IllegalStateException(message));
        } else {
            Monitoring.captureOnSpan(message, error);
        }
    }

    /** Is not reported, for a failure that is already recorded on its request. */
    public static void localError(String message, @Nullable Throwable error) {
        if (enabled) {
            Output.LOGGER.error("ERROR: " + message + (error == null ? "" : ": " + error), error);
        }
    }

    private static String format(String format, Object... args) {
        return args.length == 0 ? format : format.formatted(args);
    }

    private static void write(Severity severity, Map<String, String> fields, String line) {
        if (enabled) {
            switch (severity) {
                case ERROR -> Output.LOGGER.error(line);
                case WARN -> Output.LOGGER.warn(line);
                default -> Output.LOGGER.info(line);
            }
        }
        Monitoring.log(severity, line, fields);
    }
}
