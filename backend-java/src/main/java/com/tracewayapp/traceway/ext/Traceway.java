package com.tracewayapp.traceway.ext;

import com.tracewayapp.traceway.app.Server;
import java.time.Duration;

/**
 * Runs the server from another application's {@code main}. There is one server per process.
 *
 * <p>{@link #standalone} is the server as it is installed, configured by its environment. {@link #embedded} puts a small one into
 * an application that has a purpose of its own:
 * <pre>{@code
 * Traceway traceway = Traceway.embedded()
 *         .port(8082)
 *         .sqlitePath("traceway.db")
 *         .defaultUser("admin@example.com", password)
 *         .defaultProject("Shop", "opentelemetry", token)
 *         .start();
 * }</pre>
 *
 * <p>Either takes Spring components of the application, a {@code @Configuration} or single classes, and makes them with its own.
 * A {@code @RestController} among them serves more paths, with the annotations of the server ({@code @SignedIn},
 * {@code @CurrentUser}, ...). These beans change what the server does:
 * <ul>
 * <li>{@link com.tracewayapp.traceway.services.accounts.PlanLimits} and
 *     {@link com.tracewayapp.traceway.services.ingest.IngestPlan}: what a customer pays for;
 * <li>{@link com.tracewayapp.traceway.services.accounts.RegistrationListener},
 *     {@link com.tracewayapp.traceway.services.ingest.ReportListener} and
 *     {@link com.tracewayapp.traceway.services.notifications.AlertListener}: what happened;
 * <li>{@link com.tracewayapp.traceway.db.PostgresMigrations},
 *     {@link com.tracewayapp.traceway.services.email.EmailTemplate} and
 *     {@link com.tracewayapp.traceway.lifecycle.StartupTask}: what else it needs;
 * <li>{@link com.tracewayapp.traceway.web.limits.IngestSlots} and
 *     {@link com.tracewayapp.traceway.db.AsyncInserts}: defaults for a larger server, which the environment overrides.
 * </ul>
 */
public final class Traceway {
    private final Server server;

    Traceway(Server server) {
        this.server = server;
    }

    /**
     * Starts the server and returns once it listens. The process belongs to it: it ends the process when it is told to stop,
     * and when its configuration is wrong.
     */
    public static Traceway standalone(Class<?>... components) {
        return new Traceway(Server.standalone(components));
    }

    public static Embedded embedded() {
        return new Embedded();
    }

    /** The first port it listens on. */
    public int port() {
        return server.port();
    }

    /** A bean of the server, or one of the components it was started with. */
    public <T> T bean(Class<T> type) {
        return server.bean(type);
    }

    /** Saves what the server holds in memory, hands its work over to other instances within the limit, and stops listening. */
    public void shutdown(Duration limit) {
        server.shutdown(limit);
    }
}
