package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.auth.Jwt;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Env;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.email.EmailService;
import com.tracewayapp.traceway.http.ClientIp;
import com.tracewayapp.traceway.http.HttpServer;
import com.tracewayapp.traceway.http.IpAddresses;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.ingest.IngestDrain;
import com.tracewayapp.traceway.middleware.ForwardedForWarning;
import com.tracewayapp.traceway.middleware.SecurityHeaders;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.SelfMonitoring;
import com.tracewayapp.traceway.net.Dns;
import com.tracewayapp.traceway.ops.lifecycle.Shutdown;
import com.tracewayapp.traceway.ops.lifecycle.Termination;
import com.tracewayapp.traceway.ops.systemd.Systemd;
import com.tracewayapp.traceway.projects.ProjectCache;
import com.tracewayapp.traceway.storage.ObjectStore;
import io.opentelemetry.api.logs.Severity;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The server from start to end ({@code cmd/run.go}): the signing key, databases and migrations, the first data, caches,
 * workers, routes, and only then the listening ports. The databases and caches are shared by the whole process, so it can only
 * be started once.
 */
public final class Server {
    private static final AtomicBoolean STARTED = new AtomicBoolean();

    private final Config config;
    private final Router router = new Router();
    private final App app;
    private final List<Module> modules = new ArrayList<>();
    private final List<Module> extensions;
    private final AtomicBoolean stopping = new AtomicBoolean();

    /** A setting the server cannot run with, and what to do about it. */
    public static final class MisconfiguredException extends Exception {
        private final String hint;

        MisconfiguredException(String message, String hint) {
            super(message);
            this.hint = hint;
        }

        public String hint() {
            return hint;
        }
    }

    private Server(Config config, List<Module> extensions) {
        if (!STARTED.compareAndSet(false, true)) {
            throw new IllegalStateException("a Traceway server was already started in this process");
        }
        this.config = config;
        this.extensions = extensions;
        this.app = new App(config, router);
        modules.add(new CoreModule());
        modules.addAll(Modules.ALL);
        modules.addAll(extensions);
    }

    /** Runs with the settings of the environment and {@code .env}, and ends the process on SIGTERM and on a bad setting. */
    public static Server standalone(List<Module> extensions) throws Exception {
        Env.loadDotEnv();
        Server server = new Server(Config.fromEnv(Storage.fromSystem()), extensions);
        try {
            server.start(() -> Bootstrap.run(server.config.bootstrapFile), true);
        } catch (MisconfiguredException e) {
            System.err.println("FATAL: " + e.getMessage());
            System.err.println(e.hint());
            System.exit(1);
        }
        return server;
    }

    /** Runs inside another application, which keeps its environment and its signals to itself. */
    public static Server embedded(Config config, Runnable firstData, List<Module> extensions) throws Exception {
        Server server = new Server(config, extensions);
        server.start(firstData, false);
        return server;
    }

    private void start(Runnable firstData, boolean ownsProcess) throws Exception {
        Dns.configure();
        if (config.storage == Storage.PGCH && System.getProperty("jdk.httpclient.keepalive.timeout") == null) {
            // ClickHouse closes an idle connection after ten seconds; an insert sent on one that just closed would fail.
            System.setProperty("jdk.httpclient.keepalive.timeout", "5");
        }
        String selfMonitoringToken = startSelfMonitoring(config.monitoringTracewayURL);
        List<IpAddresses.Net> trusted = checked();
        openDatabases(ownsProcess);
        firstData.run();
        ProjectCache.refresh();
        EmailService.init(config);
        for (Module extension : extensions) {
            extension.start(app);
        }
        for (Module module : modules.subList(0, modules.size() - extensions.size())) {
            module.start(app);
        }
        route(trusted, selfMonitoringToken);

        HttpServer http = new HttpServer(router, new ClientIp(trusted, config.trustedProxyHeader));
        app.servedBy(http);
        String ports = config.ports.isEmpty() ? "80,8082" : config.ports;
        http.bind(Arrays.stream(ports.split(",")).map(String::trim).filter(port -> !port.isEmpty()).toList());
        if (ownsProcess) {
            Termination.install(() -> shutdown(App.shutdownTimeout()));
        }
        http.start();
        Systemd.ready();
    }

    /** Checks what Go checks before it opens a database. Self-monitoring gets the reason before the process ends. */
    private List<IpAddresses.Net> checked() throws MisconfiguredException {
        try {
            Jwt.init(config.jwtSecret);
        } catch (IllegalArgumentException e) {
            throw misconfigured(e.getMessage(), "Generate one with: openssl rand -hex 32");
        }
        try {
            return IpAddresses.parseNets(config.trustedProxyList());
        } catch (IllegalArgumentException e) {
            throw misconfigured("invalid TRUSTED_PROXIES: " + e.getMessage(),
                    "Use comma-separated IP addresses or CIDR ranges, for example 10.0.0.0/8,203.0.113.7");
        }
    }

    private static MisconfiguredException misconfigured(String reason, String hint) {
        Monitoring.log(Severity.FATAL, "FATAL: " + reason, Map.of());
        Monitoring.shutdown(Duration.ofSeconds(5));
        return new MisconfiguredException(reason, hint);
    }

    private void openDatabases(boolean ownsProcess) throws Exception {
        Db.init(config);
        ObjectStore.init(config);
        for (Module module : modules) {
            module.init(app);
        }
        try (AutoCloseable _ = ownsProcess ? Systemd.extendStartup() : () -> { }) {
            Db.migrate();
            for (Module module : modules) {
                module.migrated(app);
            }
        }
    }

    private void route(List<IpAddresses.Net> trusted, String selfMonitoringToken) {
        if (config.trustedProxyHeader.isEmpty()) {
            router.use(ForwardedForWarning.handler(trusted));
        }
        router.use(SecurityHeaders.SECURITY_HEADERS);
        if (!selfMonitoringToken.isEmpty()) {
            router.use(new SelfMonitoring(selfMonitoringToken));
        }
        Router.Group root = router.root();
        Router.Group api = router.group("/api");
        for (Module module : modules) {
            module.routes(app, api, root);
        }
    }

    /** The monitoring project's token, or "" when self-monitoring is off. A bad URL must not take the server down. */
    private static String startSelfMonitoring(String connectionString) {
        if (connectionString.isEmpty()) {
            return "";
        }
        try {
            String token = Monitoring.setup(connectionString, "", Monitoring.buildVersion()).token();
            IngestDrain.exempt(token);
            Log.logf("Self-monitoring enabled (service name: %s)", Monitoring.serviceName());
            return token;
        } catch (IllegalArgumentException e) {
            Log.logf("WARNING: self-monitoring is off: %s", e.getMessage());
            return "";
        }
    }

    /** The first port it listens on. */
    public int port() {
        return app.http().localPort();
    }

    /**
     * Saves what is held in memory and hands work over to other instances, within the limit. It answers requests until the
     * process ends, or until {@link #close}.
     */
    public void shutdown(Duration limit) {
        if (stopping.compareAndSet(false, true)) {
            Shutdown.of(app, modules, limit).run();
        }
    }

    /** Stops listening, for an application that goes on without the server. */
    public void close() {
        app.http().stop();
    }
}
