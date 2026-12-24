package com.tracewayapp.traceway.ext;

import com.tracewayapp.traceway.app.Server;

import java.time.Duration;
import java.util.List;

/**
 * Runs the server from another application's {@code main}. There is one server per process.
 *
 * <p>{@link #standalone} is the server as it is installed, configured by its environment, with extensions. {@link #embedded}
 * puts a small one into an application that has a purpose of its own:
 * <pre>{@code
 * Traceway traceway = Traceway.embedded()
 *         .port(8082)
 *         .sqlitePath("traceway.db")
 *         .defaultUser("admin@example.com", password)
 *         .defaultProject("Shop", "opentelemetry", token)
 *         .start();
 * }</pre>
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
    public static Traceway standalone(Extension... extensions) throws Exception {
        return new Traceway(Server.standalone(List.of(module(List.of(extensions)))));
    }

    public static Embedded embedded() {
        return new Embedded();
    }

    static com.tracewayapp.traceway.app.Module module(List<Extension> extensions) {
        Extensions all = new Extensions();
        extensions.forEach(extension -> extension.extend(all));
        return all.module();
    }

    /** The first port it listens on. */
    public int port() {
        return server.port();
    }

    /** Saves what the server holds in memory, hands its work over to other instances within the limit, and stops listening. */
    public void shutdown(Duration limit) {
        server.shutdown(limit);
        server.close();
    }
}
