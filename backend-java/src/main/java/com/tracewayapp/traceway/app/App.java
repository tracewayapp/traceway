package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.Router;

import java.time.Duration;

/** What a module sees of the running server. */
public final class App {
    private final Config config;
    private final Router router;
    /** {@code System.nanoTime()} at which the shutdown has to be over; null while the server runs. */
    private volatile Long shutdownDeadline;

    public App(Config config, Router router) {
        this.config = config;
        this.router = router;
    }

    public Config config() {
        return config;
    }

    public Router router() {
        return router;
    }

    /** True from the start of the shutdown: a handler that waits has to answer now. */
    public boolean shuttingDown() {
        return shutdownDeadline != null;
    }

    /** What is left of {@code SHUTDOWN_TIMEOUT_SECONDS} for a module that is being stopped. */
    public Duration shutdownTimeLeft() {
        Long deadline = shutdownDeadline;
        return deadline == null ? shutdownTimeout() : Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
    }

    private static Duration shutdownTimeout() {
        String value = System.getenv("SHUTDOWN_TIMEOUT_SECONDS");
        try {
            int seconds = Integer.parseInt(value == null ? "" : value);
            if (seconds >= 1 && seconds <= 3600) {
                return Duration.ofSeconds(seconds);
            }
        } catch (NumberFormatException e) {
            // The default applies.
        }
        return Duration.ofSeconds(25);
    }

    /** Called by {@code Main} before the server stops. */
    public void markShuttingDown() {
        shutdownDeadline = System.nanoTime() + shutdownTimeout().toNanos();
    }
}
