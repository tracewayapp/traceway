package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.HttpServer;
import com.tracewayapp.traceway.http.Router;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Duration;

/** What a module sees of the running server. */
@Singleton
public final class App {
    private final Config config;
    private final Router router;
    private volatile HttpServer http;
    /** {@code System.nanoTime()} at which the shutdown has to be over; null while the server runs. */
    private volatile Long shutdownDeadline;

    @Inject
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

    /** The server, once it is about to listen; for a handler that calls the API itself. */
    public HttpServer http() {
        return http;
    }

    /** Called before the server starts. */
    public void servedBy(HttpServer server) {
        http = server;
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

    /** {@code SHUTDOWN_TIMEOUT_SECONDS}. */
    public static Duration shutdownTimeout() {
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

    /** Called before the server stops. */
    public void markShuttingDown(Duration limit) {
        shutdownDeadline = System.nanoTime() + limit.toNanos();
    }
}
