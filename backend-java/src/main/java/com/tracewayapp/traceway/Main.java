package com.tracewayapp.traceway;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Bootstrap;
import com.tracewayapp.traceway.app.CoreModule;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.Modules;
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
import com.tracewayapp.traceway.ops.lifecycle.Termination;
import com.tracewayapp.traceway.ops.systemd.Systemd;
import com.tracewayapp.traceway.projects.ProjectCache;
import com.tracewayapp.traceway.storage.ObjectStore;
import io.opentelemetry.api.logs.Severity;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The standalone server ({@code cmd/run.go}): configuration, the signing key, databases and migrations, the
 * bootstrap file, caches, workers, routes, and only then the listening ports.
 */
public final class Main {
    private Main() {}

    public static void main(String[] args) {
        try {
            start();
        } catch (Exception | Error e) {
            // Threads that are already running would keep a server alive that never opened its port.
            Log.localError("FATAL: the server could not start", e);
            System.exit(2);
        }
    }

    private static void start() throws Exception {
        Dns.configure();
        Env.loadDotEnv();
        Config cfg = Config.fromEnv(Storage.fromSystem());
        if (cfg.storage == Storage.PGCH && System.getProperty("jdk.httpclient.keepalive.timeout") == null) {
            // ClickHouse closes an idle connection after ten seconds; an insert sent on one that just closed would fail.
            System.setProperty("jdk.httpclient.keepalive.timeout", "5");
        }
        String selfMonitoringToken = startSelfMonitoring(cfg.monitoringTracewayURL);
        try {
            Jwt.init(cfg.jwtSecret);
        } catch (IllegalArgumentException e) {
            exit("FATAL: " + e.getMessage(), "Generate one with: openssl rand -hex 32");
        }
        List<IpAddresses.Net> trusted = null;
        try {
            trusted = IpAddresses.parseNets(cfg.trustedProxyList());
        } catch (IllegalArgumentException e) {
            exit("FATAL: invalid TRUSTED_PROXIES: " + e.getMessage(),
                    "Use comma-separated IP addresses or CIDR ranges, for example 10.0.0.0/8,203.0.113.7");
        }

        Router router = new Router();
        App app = new App(cfg, router);
        List<Module> modules = new ArrayList<>();
        modules.add(new CoreModule());
        modules.addAll(Modules.ALL);

        Db.init(cfg);
        ObjectStore.init(cfg);
        for (Module m : modules) {
            m.init(app);
        }
        try (AutoCloseable _ = Systemd.extendStartup()) {
            Db.migrate();
            for (Module m : modules) {
                m.migrated(app);
            }
        }
        Bootstrap.run(cfg.bootstrapFile);
        ProjectCache.refresh();
        EmailService.init(cfg);
        for (Module m : modules) {
            m.start(app);
        }

        if (cfg.trustedProxyHeader.isEmpty()) {
            router.use(ForwardedForWarning.handler(trusted));
        }
        router.use(SecurityHeaders.SECURITY_HEADERS);
        if (!selfMonitoringToken.isEmpty()) {
            router.use(new SelfMonitoring(selfMonitoringToken));
        }
        Router.Group root = router.root();
        Router.Group api = router.group("/api");
        for (Module m : modules) {
            m.routes(app, api, root);
        }

        HttpServer server = new HttpServer(router, new ClientIp(trusted, cfg.trustedProxyHeader));
        app.servedBy(server);
        String ports = cfg.ports.isEmpty() ? "80,8082" : cfg.ports;
        List<String> list = new ArrayList<>();
        for (String p : ports.split(",")) {
            if (!p.trim().isEmpty()) {
                list.add(p.trim());
            }
        }
        server.bind(list);
        Termination.install(app, modules);
        server.start();
        Systemd.ready();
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

    /** Self-monitoring already runs when the configuration is checked, so it gets the reason before the process ends. */
    private static void exit(String reason, String hint) {
        System.err.println(reason);
        System.err.println(hint);
        Monitoring.log(Severity.FATAL, reason, Map.of());
        Monitoring.shutdown(Duration.ofSeconds(5));
        System.exit(1);
    }
}
