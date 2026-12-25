package com.tracewayapp.traceway.ext;

import com.tracewayapp.traceway.app.SeedData;
import com.tracewayapp.traceway.app.Server;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Env;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.config.Storage;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Options of a server inside another application. The environment belongs to that application, so only names that cannot mean
 * anything else are read from it: never {@code JWT_SECRET}, {@code PORTS} or a database address.
 */
public final class Embedded {
    /** The settings an embedded server still takes from the environment. */
    static final Set<String> FROM_ENVIRONMENT = Set.of(
            "SMTP_ENABLED", "SMTP_HOST", "SMTP_PORT", "SMTP_USERNAME", "SMTP_PASSWORD", "SMTP_FROM",
            "ONCALL_POLL_SECONDS", "OUTBOX_POLL_SECONDS", "NOTIFICATION_POLL_SECONDS",
            "SLO_POLL_SECONDS", "SLO_COMPUTE_WORKERS", "SLO_COMPUTE_TIMEOUT_SECONDS",
            "SYNTHETICS_POLL_SECONDS", "SYNTHETICS_BROWSER_MODE", "SYNTHETICS_BROWSER_SANDBOX", "SYNTHETICS_HTTP_CONCURRENCY",
            "SYNTHETICS_BROWSER_CONCURRENCY", "SYNTHETICS_ALLOW_PRIVATE_TARGETS", "SYNTHETICS_PLAYWRIGHT_DIR",
            "SYNTHETICS_SCREENSHOT_RETENTION_DAYS", "SYNTHETICS_RUNNER_SECRET",
            "HEALTH_DEEP_TOKEN", "TRUSTED_PROXIES", "TRUSTED_PROXY_HEADER",
            "TWILIO_ACCOUNT_SID", "TWILIO_AUTH_TOKEN", "TWILIO_FROM_NUMBER", "TWILIO_MESSAGING_SERVICE_SID",
            "ALLOW_PRIVATE_NOTIFICATION_TARGETS", "REPORT_MAX_BODY_MB",
            "SQLITE_CACHE_SIZE_MB", "DUCKDB_MEMORY_LIMIT", "DUCKDB_THREADS", "DUCKDB_CHECKPOINT_THRESHOLD", "DUCKDB_RETENTION_DAYS",
            "OAUTH_SESSION_SECRET", "GOOGLE_CLIENT_ID", "GOOGLE_CLIENT_SECRET", "GITHUB_CLIENT_ID", "GITHUB_CLIENT_SECRET",
            "OIDC_CLIENT_ID", "OIDC_CLIENT_SECRET", "OIDC_DISCOVERY_URL", "OIDC_DISPLAY_NAME", "OIDC_AUTO_CREATE_USERS",
            "OIDC_ORG_CLAIM", "OIDC_EXTRA_SCOPES", "OIDC_ROLE_CLAIM", "OIDC_ROLE_MAP", "OIDC_AUTH_URL", "OIDC_TOKEN_URL",
            "OIDC_USER_INFO_URL", "DISABLE_PASSWORD_LOGIN",
            "SOURCEMAP_CACHE_MAX_ENTRIES", "SOURCEMAP_CACHE_MAX_BYTES_MB", "SOURCEMAP_CACHE_TYPE", "SOURCEMAP_DISK_CACHE_PATH",
            "SOURCEMAP_DISK_CACHE_MAX_MB", "SYMBOLICATOR_PARSER");

    private final List<Class<?>> components = new ArrayList<>();
    private final List<SeedData.Project> projects = new ArrayList<>();
    private Storage storage = Storage.SQLITE;
    private int port = 8082;
    private String sqlitePath = ":memory:";
    private String serverUrl = "";
    private String monitoringUrl = "";
    private String jwtSecret;
    private SeedData.User user;
    private boolean logging = true;

    Embedded() {}

    public Embedded port(int port) {
        this.port = port;
        return this;
    }

    /** Where the main database is kept, in memory by default; the telemetry database is next to it. */
    public Embedded sqlitePath(String path) {
        this.sqlitePath = path;
        return this;
    }

    /** Keeps telemetry in DuckDB, which reads large amounts of it much faster than SQLite. */
    public Embedded duckDb() {
        this.storage = Storage.DUCKDB;
        return this;
    }

    /** The address of the dashboard in links, {@code http://localhost:<port>} by default. */
    public Embedded serverUrl(String url) {
        this.serverUrl = url;
        return this;
    }

    /** Creates an organization with this owner, unless the user exists. */
    public Embedded defaultUser(String email, String password) {
        this.user = new SeedData.User(email, password);
        return this;
    }

    /** Creates a project for the default user, with a token the application can send telemetry with at once. */
    public Embedded defaultProject(String name, String framework, String token) {
        return defaultProject(name, framework, token, "");
    }

    /** @param sourceMapToken uploads source maps and symbols of the project */
    public Embedded defaultProject(String name, String framework, String token, String sourceMapToken) {
        projects.add(new SeedData.Project(name, framework, token, sourceMapToken));
        return this;
    }

    /** Where the server reports about itself: {@code <project token>@<url of another Traceway>}. */
    public Embedded monitoringUrl(String url) {
        this.monitoringUrl = url;
        return this;
    }

    /**
     * Signs dashboard sessions, at least 32 characters. Without it {@code TRACEWAY_JWT_SECRET} counts, and without that every
     * start has a key of its own, which signs everybody out.
     */
    public Embedded jwtSecret(String secret) {
        this.jwtSecret = secret;
        return this;
    }

    /** Keeps the server's log out of the application's output. */
    public Embedded disableLogging() {
        this.logging = false;
        return this;
    }

    /** Adds a Spring component of the application, see {@link Traceway}. */
    public Embedded component(Class<?> component) {
        components.add(component);
        return this;
    }

    /**
     * Starts the server and returns once it listens. The application keeps its signal handling, and should call
     * {@link Traceway#shutdown} before it ends.
     *
     * @throws Server.MisconfiguredException for a setting the server refuses, such as a short secret
     */
    public Traceway start() throws Exception {
        Log.setEnabled(logging);
        Map<String, String> settings = settings();
        return new Traceway(Server.embedded(new Config(storage, name -> setting(settings, name)),
                new SeedData(user, projects, settings.get("APP_BASE_URL")), components.toArray(Class<?>[]::new)));
    }

    private static String setting(Map<String, String> settings, String name) {
        String value = settings.get(name);
        return value != null ? value : FROM_ENVIRONMENT.contains(name) ? Env.get(name) : "";
    }

    private Map<String, String> settings() {
        Map<String, String> settings = new HashMap<>();
        settings.put("JWT_SECRET", secret(Env::lookup));
        settings.put("DB_TYPE", "sqlite");
        settings.put("SQLITE_PATH", sqlitePath);
        settings.put("STORAGE_TYPE", "local");
        settings.put("STORAGE_PATH", "./storage");
        settings.put("API_ONLY", "false");
        settings.put("PORTS", String.valueOf(port));
        settings.put("APP_BASE_URL", serverUrl.isEmpty() ? "http://localhost:" + port : serverUrl);
        settings.put("MONITORING_TRACEWAY_URL", monitoringUrl);
        return settings;
    }

    /** An empty {@code TRACEWAY_JWT_SECRET} is a mistake to report, not a reason to make a key up. */
    String secret(UnaryOperator<String> environment) {
        String configured = jwtSecret != null ? jwtSecret : environment.apply("TRACEWAY_JWT_SECRET");
        if (configured != null) {
            return configured;
        }
        Log.info("No JWT secret configured, using a random one for this run. Dashboard sessions will not survive a restart. "
                + "Pass jwtSecret(secret) (32+ characters) or set TRACEWAY_JWT_SECRET to keep them.");
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        return HexFormat.of().formatHex(random);
    }
}
