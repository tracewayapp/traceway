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
import com.tracewayapp.traceway.middleware.ForwardedForWarning;
import com.tracewayapp.traceway.middleware.SecurityHeaders;
import com.tracewayapp.traceway.net.Dns;
import com.tracewayapp.traceway.projects.ProjectCache;
import com.tracewayapp.traceway.storage.ObjectStore;

import java.util.ArrayList;
import java.util.List;

/**
 * The standalone server ({@code cmd/run.go}): configuration, the signing key, databases and migrations, the
 * bootstrap file, caches, workers, routes, and only then the listening ports.
 */
public final class Main {
    private Main() {}

    public static void main(String[] args) throws Exception {
        Dns.configure();
        Env.loadDotEnv();
        Config cfg = Config.fromEnv(Storage.fromSystem());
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
        Db.migrate();
        for (Module m : modules) {
            m.migrated(app);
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
        Router.Group root = router.root();
        Router.Group api = router.group("/api");
        for (Module m : modules) {
            m.routes(app, api, root);
        }

        HttpServer server = new HttpServer(router, new ClientIp(trusted, cfg.trustedProxyHeader));
        String ports = cfg.ports.isEmpty() ? "80,8082" : cfg.ports;
        List<String> list = new ArrayList<>();
        for (String p : ports.split(",")) {
            if (!p.trim().isEmpty()) {
                list.add(p.trim());
            }
        }
        try {
            server.bind(list);
        } catch (IllegalStateException e) {
            Log.logf("%s", e.getMessage());
            System.exit(2);
        }
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("shutdown").unstarted(() -> {
            app.markShuttingDown();
            server.stop();
            for (Module m : modules.reversed()) {
                try {
                    m.stop(app);
                } catch (RuntimeException e) {
                    Log.error("stopping " + m.name(), e);
                }
            }
        }));
        server.start();
    }

    private static void exit(String reason, String hint) {
        System.err.println(reason);
        System.err.println(hint);
        System.exit(1);
    }
}
