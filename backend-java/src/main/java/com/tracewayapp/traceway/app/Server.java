package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.TracewayApplication;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Env;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.lifecycle.ShutdownClock;
import com.tracewayapp.traceway.lifecycle.Systemd;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.net.Dns;
import com.tracewayapp.traceway.security.Jwt;
import com.tracewayapp.traceway.util.IpAddresses;
import io.opentelemetry.api.logs.Severity;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import jdk.management.VirtualThreadSchedulerMXBean;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Starts the Spring application with the settings of this process or of the application around it. Monitoring and the caches
 * are shared by the whole process, so a server can only be started once.
 */
public final class Server {
    private static final AtomicBoolean STARTED = new AtomicBoolean();
    private static final int EXTRA_CARRIERS = 16;

    private final ConfigurableApplicationContext context;

    private Server(ConfigurableApplicationContext context) {
        this.context = context;
    }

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

    /**
     * Runs with the settings of the environment and {@code .env}, and ends the process on SIGTERM and on a bad setting.
     *
     * @param components of an application that adds to the server
     */
    public static Server standalone(Class<?>... components) {
        Log.configure();
        Env.loadDotEnv();
        try {
            Server server = start(Config.fromEnv(Storage.fromSystem()), null, components);
            Systemd.ready();
            return server;
        } catch (MisconfiguredException e) {
            System.err.println("FATAL: " + e.getMessage());
            System.err.println(e.hint());
            System.exit(1);
            throw new IllegalStateException(e);
        }
    }

    /** Runs inside another application, which keeps its environment and its signals to itself. */
    public static Server embedded(Config config, SeedData seed, Class<?>... components) throws MisconfiguredException {
        return start(config, seed, components);
    }

    private static Server start(Config config, SeedData seed, Class<?>... components) throws MisconfiguredException {
        if (!STARTED.compareAndSet(false, true)) {
            throw new IllegalStateException("a Traceway server was already started in this process");
        }
        Dns.configure();
        addCarriers();
        if (config.storage() == Storage.PGCH && System.getProperty("jdk.httpclient.keepalive.timeout") == null) {
            // ClickHouse closes an idle connection after ten seconds; an insert sent on one that just closed would fail.
            System.setProperty("jdk.httpclient.keepalive.timeout", "5");
        }
        String selfMonitoringToken = startSelfMonitoring(config.server().monitoringUrl());
        ServerOptions options = new ServerOptions(config, seed, selfMonitoringToken, checked(config));
        return new Server(new SpringApplicationBuilder(TracewayApplication.class)
                .sources(components)
                .web(WebApplicationType.SERVLET)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false)
                .registerShutdownHook(options.ownsProcess())
                .properties(Map.of(Storage.PROPERTY, config.storage().name(),
                        "spring.lifecycle.timeout-per-shutdown-phase", ShutdownClock.limit().toString()))
                .initializers(context -> context.getBeanFactory().registerSingleton("serverOptions", options))
                .run());
    }

    /**
     * Every request has a virtual thread, and one that computes or is in native code, as SQLite and DuckDB are, does not let go
     * of the platform thread that carries it. The JVM has one of those per CPU, so two uploads on two CPUs would keep all other
     * requests waiting.
     */
    private static void addCarriers() {
        if (Stream.of("parallelism", "maxPoolSize").allMatch(name -> System.getProperty("jdk.virtualThreadScheduler." + name) == null)) {
            VirtualThreadSchedulerMXBean scheduler = ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class);
            scheduler.setParallelism(Runtime.getRuntime().availableProcessors() + EXTRA_CARRIERS);
        }
    }

    /** What has to be right before a database is opened. Self-monitoring gets the reason before the process ends. */
    private static List<IpAddresses.Net> checked(Config config) throws MisconfiguredException {
        try {
            Jwt.requireUsable(config.security().jwtSecret());
        } catch (IllegalArgumentException e) {
            throw misconfigured(e.getMessage(), "Generate one with: openssl rand -hex 32");
        }
        try {
            return IpAddresses.parseNets(config.server().trustedProxies());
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

    /** The monitoring project's token, or "" when self-monitoring is off. A bad URL must not take the server down. */
    private static String startSelfMonitoring(String connectionString) {
        if (connectionString.isEmpty()) {
            return "";
        }
        try {
            String token = Monitoring.setup(connectionString, "", Monitoring.buildVersion()).token();
            Log.info("Self-monitoring enabled (service name: %s)", Monitoring.serviceName());
            return token;
        } catch (IllegalArgumentException e) {
            Log.warn("self-monitoring is off: %s", e.getMessage());
            return "";
        }
    }

    /** One of its parts. */
    public <T> T bean(Class<T> type) {
        return context.getBean(type);
    }

    /** The first port it listens on. */
    public int port() {
        return ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    /** Saves what is held in memory, hands work over to other instances within the limit, and stops listening. */
    public void shutdown(Duration limit) {
        context.getBean(ShutdownClock.class).limitTo(limit);
        context.close();
    }
}
