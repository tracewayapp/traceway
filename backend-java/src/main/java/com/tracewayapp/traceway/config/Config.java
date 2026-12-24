package com.tracewayapp.traceway.config;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Every environment variable the Go server reads ({@code config.Cfg}, documented in
 * {@code dev-docs/environment.md}). Values are kept as the raw strings Go keeps, and interpreted where they are
 * used, exactly as the Go code does.
 */
@Singleton
public final class Config {
    /** The storage combination: the Go build tags, chosen at runtime by the launcher. */
    public final Storage storage;

    /** JWT_SECRET */
    public final String jwtSecret;
    /** DB_TYPE */
    public final String dbType;
    /** POSTGRES_HOST */
    public final String postgresHost;
    /** POSTGRES_PORT */
    public final String postgresPort;
    /** POSTGRES_DATABASE */
    public final String postgresDatabase;
    /** POSTGRES_USERNAME */
    public final String postgresUsername;
    /** POSTGRES_PASSWORD */
    public final String postgresPassword;
    /** POSTGRES_SSLMODE */
    public final String postgresSSLMode;
    /** SQLITE_PATH */
    public final String sqlitePath;
    /** BOOTSTRAP_FILE */
    public final String bootstrapFile;
    /** SQLITE_CACHE_SIZE_MB */
    public final String sqliteCacheSizeMB;
    /** DUCKDB_MEMORY_LIMIT */
    public final String duckDBMemoryLimit;
    /** DUCKDB_THREADS */
    public final String duckDBThreads;
    /** DUCKDB_CHECKPOINT_THRESHOLD */
    public final String duckDBCheckpointThreshold;
    /** CLICKHOUSE_SERVER */
    public final String clickhouseServer;
    /** CLICKHOUSE_DATABASE */
    public final String clickhouseDatabase;
    /** CLICKHOUSE_USERNAME */
    public final String clickhouseUsername;
    /** CLICKHOUSE_PASSWORD */
    public final String clickhousePassword;
    /** CLICKHOUSE_TLS */
    public final String clickhouseTLS;
    /** STORAGE_TYPE */
    public final String storageType;
    /** STORAGE_PATH */
    public final String storagePath;
    /** S3_BUCKET */
    public final String s3Bucket;
    /** S3_REGION */
    public final String s3Region;
    /** S3_ACCESS_KEY */
    public final String s3AccessKey;
    /** S3_SECRET_KEY */
    public final String s3SecretKey;
    /** S3_ENDPOINT */
    public final String s3Endpoint;
    /** SQLITE_RETENTION_DAYS */
    public final String sqliteRetentionDays;
    /** DUCKDB_RETENTION_DAYS */
    public final String duckDBRetentionDays;
    /** LOG_RECORDS_MAX_ROWS */
    public final String logRecordsMaxRows;
    /** SESSION_RECORDING_RETENTION_DAYS */
    public final String sessionRecordingRetentionDays;
    /** SESSION_RECORDING_UPLOAD_WORKERS */
    public final String sessionRecordingUploadWorkers;
    /** SESSION_RECORDING_UPLOAD_QUEUE_SIZE */
    public final String sessionRecordingUploadQueueSize;
    /** PROFILE_ARCHIVE_RAW */
    public final String profileArchiveRaw;
    /** PROFILE_RETENTION_DAYS */
    public final String profileRetentionDays;
    /** V2_MOVE_OVER */
    public final String v2MoveOver;
    /** V2_MOVE_OVER_OLDEST */
    public final String v2MoveOverOldest;
    /** V2_MOVE_OVER_WORKERS */
    public final String v2MoveOverWorkers;
    /** METRIC_ROLLUP_REPAIR */
    public final String metricRollupRepair;
    /** SOURCEMAP_CACHE_MAX_ENTRIES */
    public final String sourceMapCacheMaxEntries;
    /** SOURCEMAP_CACHE_MAX_BYTES_MB */
    public final String sourceMapCacheMaxBytesMB;
    /** SOURCEMAP_CACHE_TYPE */
    public final String sourceMapCacheType;
    /** SOURCEMAP_DISK_CACHE_PATH */
    public final String sourceMapDiskCachePath;
    /** SOURCEMAP_DISK_CACHE_MAX_MB */
    public final String sourceMapDiskCacheMaxMB;
    /** SYMBOLICATOR_PARSER */
    public final String symbolicatorParser;
    /** NOTIFICATION_POLL_SECONDS */
    public final String notificationPollSeconds;
    /** OPAMP_POLL_INTERVAL_SECONDS */
    public final String opampPollSeconds;
    /** ONCALL_POLL_SECONDS */
    public final String oncallPollSeconds;
    /** OUTBOX_POLL_SECONDS */
    public final String outboxPollSeconds;
    /** SLO_POLL_SECONDS */
    public final String sloPollSeconds;
    /** SLO_COMPUTE_WORKERS */
    public final String sloComputeWorkers;
    /** SLO_COMPUTE_TIMEOUT_SECONDS */
    public final String sloComputeTimeoutSecs;
    /** SYNTHETICS_POLL_SECONDS */
    public final String syntheticsPollSeconds;
    /** SYNTHETICS_BROWSER_MODE */
    public final String syntheticsBrowserMode;
    /** SYNTHETICS_BROWSER_SANDBOX */
    public final String syntheticsBrowserSandbox;
    /** SYNTHETICS_HTTP_CONCURRENCY */
    public final String syntheticsHTTPConcurrency;
    /** SYNTHETICS_BROWSER_CONCURRENCY */
    public final String syntheticsBrowserConcurrency;
    /** SYNTHETICS_ALLOW_PRIVATE_TARGETS */
    public final String syntheticsAllowPrivateTargets;
    /** SYNTHETICS_PLAYWRIGHT_DIR */
    public final String syntheticsPlaywrightDir;
    /** SYNTHETICS_SCREENSHOT_RETENTION_DAYS */
    public final String syntheticsScreenshotRetentionDays;
    /** SYNTHETICS_RUNNER_SECRET */
    public final String syntheticsRunnerSecret;
    /** HEALTH_DEEP_TOKEN */
    public final String healthDeepToken;
    /** ALLOW_PRIVATE_NOTIFICATION_TARGETS */
    public final String allowPrivateNotificationTargets;
    /** TWILIO_ACCOUNT_SID */
    public final String twilioAccountSID;
    /** TWILIO_AUTH_TOKEN */
    public final String twilioAuthToken;
    /** TWILIO_FROM_NUMBER */
    public final String twilioFromNumber;
    /** TWILIO_MESSAGING_SERVICE_SID */
    public final String twilioMessagingServiceSID;
    /** SMTP_ENABLED */
    public final String smtpEnabled;
    /** SMTP_HOST */
    public final String smtpHost;
    /** SMTP_PORT */
    public final String smtpPort;
    /** SMTP_USERNAME */
    public final String smtpUsername;
    /** SMTP_PASSWORD */
    public final String smtpPassword;
    /** SMTP_FROM */
    public final String smtpFrom;
    /** APP_BASE_URL */
    public final String appBaseURL;
    /** TRUSTED_PROXIES */
    public final String trustedProxies;
    /** TRUSTED_PROXY_HEADER */
    public final String trustedProxyHeader;
    /** EMAIL_PREVIEW_ENABLED */
    public final String emailPreviewEnabled;
    /** CLOUD_MODE */
    public final String cloudMode;
    /** MONITORING_TRACEWAY_URL */
    public final String monitoringTracewayURL;
    /** API_ONLY */
    public final String apiOnly;
    /** PORTS */
    public final String ports;
    /** TURNSTILE_SECRET_KEY */
    public final String turnstileSecretKey;
    /** REPORT_MAX_BODY_MB */
    public final String reportMaxBodyMB;
    /** GOOGLE_CLIENT_ID */
    public final String googleClientID;
    /** GOOGLE_CLIENT_SECRET */
    public final String googleClientSecret;
    /** GITHUB_CLIENT_ID */
    public final String gitHubClientID;
    /** GITHUB_CLIENT_SECRET */
    public final String gitHubClientSecret;
    /** OAUTH_SESSION_SECRET */
    public final String oauthSessionSecret;
    /** OIDC_CLIENT_ID */
    public final String oidcClientID;
    /** OIDC_CLIENT_SECRET */
    public final String oidcClientSecret;
    /** OIDC_DISCOVERY_URL */
    public final String oidcDiscoveryURL;
    /** OIDC_DISPLAY_NAME */
    public final String oidcDisplayName;
    /** OIDC_AUTO_CREATE_USERS */
    public final String oidcAutoCreateUsers;
    /** OIDC_ORG_CLAIM */
    public final String oidcOrgClaim;
    /** OIDC_EXTRA_SCOPES */
    public final String oidcExtraScopes;
    /** OIDC_ROLE_CLAIM */
    public final String oidcRoleClaim;
    /** OIDC_ROLE_MAP */
    public final String oidcRoleMap;
    /** OIDC_AUTH_URL */
    public final String oidcAuthURL;
    /** OIDC_TOKEN_URL */
    public final String oidcTokenURL;
    /** OIDC_USER_INFO_URL */
    public final String oidcUserInfoURL;
    /** DISABLE_PASSWORD_LOGIN */
    public final String disablePasswordLogin;

    @Inject
    public Config(Storage storage, Function<String, String> env) {
        this.storage = storage;
        jwtSecret = env.apply("JWT_SECRET");
        dbType = dbTypeFrom(env.apply("DB_TYPE"), storage);
        postgresHost = env.apply("POSTGRES_HOST");
        postgresPort = env.apply("POSTGRES_PORT");
        postgresDatabase = env.apply("POSTGRES_DATABASE");
        postgresUsername = env.apply("POSTGRES_USERNAME");
        postgresPassword = env.apply("POSTGRES_PASSWORD");
        postgresSSLMode = env.apply("POSTGRES_SSLMODE");
        sqlitePath = env.apply("SQLITE_PATH");
        bootstrapFile = env.apply("BOOTSTRAP_FILE");
        sqliteCacheSizeMB = env.apply("SQLITE_CACHE_SIZE_MB");
        duckDBMemoryLimit = env.apply("DUCKDB_MEMORY_LIMIT");
        duckDBThreads = env.apply("DUCKDB_THREADS");
        duckDBCheckpointThreshold = env.apply("DUCKDB_CHECKPOINT_THRESHOLD");
        clickhouseServer = env.apply("CLICKHOUSE_SERVER");
        clickhouseDatabase = env.apply("CLICKHOUSE_DATABASE");
        clickhouseUsername = env.apply("CLICKHOUSE_USERNAME");
        clickhousePassword = env.apply("CLICKHOUSE_PASSWORD");
        clickhouseTLS = env.apply("CLICKHOUSE_TLS");
        storageType = env.apply("STORAGE_TYPE");
        storagePath = env.apply("STORAGE_PATH");
        s3Bucket = env.apply("S3_BUCKET");
        s3Region = env.apply("S3_REGION");
        s3AccessKey = env.apply("S3_ACCESS_KEY");
        s3SecretKey = env.apply("S3_SECRET_KEY");
        s3Endpoint = env.apply("S3_ENDPOINT");
        sqliteRetentionDays = env.apply("SQLITE_RETENTION_DAYS");
        duckDBRetentionDays = env.apply("DUCKDB_RETENTION_DAYS");
        logRecordsMaxRows = env.apply("LOG_RECORDS_MAX_ROWS");
        sessionRecordingRetentionDays = env.apply("SESSION_RECORDING_RETENTION_DAYS");
        sessionRecordingUploadWorkers = env.apply("SESSION_RECORDING_UPLOAD_WORKERS");
        sessionRecordingUploadQueueSize = env.apply("SESSION_RECORDING_UPLOAD_QUEUE_SIZE");
        profileArchiveRaw = env.apply("PROFILE_ARCHIVE_RAW");
        profileRetentionDays = env.apply("PROFILE_RETENTION_DAYS");
        v2MoveOver = env.apply("V2_MOVE_OVER");
        v2MoveOverOldest = env.apply("V2_MOVE_OVER_OLDEST");
        v2MoveOverWorkers = env.apply("V2_MOVE_OVER_WORKERS");
        metricRollupRepair = env.apply("METRIC_ROLLUP_REPAIR");
        sourceMapCacheMaxEntries = env.apply("SOURCEMAP_CACHE_MAX_ENTRIES");
        sourceMapCacheMaxBytesMB = env.apply("SOURCEMAP_CACHE_MAX_BYTES_MB");
        sourceMapCacheType = env.apply("SOURCEMAP_CACHE_TYPE");
        sourceMapDiskCachePath = env.apply("SOURCEMAP_DISK_CACHE_PATH");
        sourceMapDiskCacheMaxMB = env.apply("SOURCEMAP_DISK_CACHE_MAX_MB");
        symbolicatorParser = env.apply("SYMBOLICATOR_PARSER");
        notificationPollSeconds = env.apply("NOTIFICATION_POLL_SECONDS");
        opampPollSeconds = env.apply("OPAMP_POLL_INTERVAL_SECONDS");
        oncallPollSeconds = env.apply("ONCALL_POLL_SECONDS");
        outboxPollSeconds = env.apply("OUTBOX_POLL_SECONDS");
        sloPollSeconds = env.apply("SLO_POLL_SECONDS");
        sloComputeWorkers = env.apply("SLO_COMPUTE_WORKERS");
        sloComputeTimeoutSecs = env.apply("SLO_COMPUTE_TIMEOUT_SECONDS");
        syntheticsPollSeconds = env.apply("SYNTHETICS_POLL_SECONDS");
        syntheticsBrowserMode = env.apply("SYNTHETICS_BROWSER_MODE");
        syntheticsBrowserSandbox = env.apply("SYNTHETICS_BROWSER_SANDBOX");
        syntheticsHTTPConcurrency = env.apply("SYNTHETICS_HTTP_CONCURRENCY");
        syntheticsBrowserConcurrency = env.apply("SYNTHETICS_BROWSER_CONCURRENCY");
        syntheticsAllowPrivateTargets = env.apply("SYNTHETICS_ALLOW_PRIVATE_TARGETS");
        syntheticsPlaywrightDir = env.apply("SYNTHETICS_PLAYWRIGHT_DIR");
        syntheticsScreenshotRetentionDays = env.apply("SYNTHETICS_SCREENSHOT_RETENTION_DAYS");
        syntheticsRunnerSecret = env.apply("SYNTHETICS_RUNNER_SECRET");
        healthDeepToken = env.apply("HEALTH_DEEP_TOKEN");
        allowPrivateNotificationTargets = env.apply("ALLOW_PRIVATE_NOTIFICATION_TARGETS");
        twilioAccountSID = env.apply("TWILIO_ACCOUNT_SID");
        twilioAuthToken = env.apply("TWILIO_AUTH_TOKEN");
        twilioFromNumber = env.apply("TWILIO_FROM_NUMBER");
        twilioMessagingServiceSID = env.apply("TWILIO_MESSAGING_SERVICE_SID");
        smtpEnabled = env.apply("SMTP_ENABLED");
        smtpHost = env.apply("SMTP_HOST");
        smtpPort = env.apply("SMTP_PORT");
        smtpUsername = env.apply("SMTP_USERNAME");
        smtpPassword = env.apply("SMTP_PASSWORD");
        smtpFrom = env.apply("SMTP_FROM");
        appBaseURL = env.apply("APP_BASE_URL");
        trustedProxies = env.apply("TRUSTED_PROXIES");
        trustedProxyHeader = env.apply("TRUSTED_PROXY_HEADER");
        emailPreviewEnabled = env.apply("EMAIL_PREVIEW_ENABLED");
        cloudMode = env.apply("CLOUD_MODE");
        monitoringTracewayURL = env.apply("MONITORING_TRACEWAY_URL");
        apiOnly = env.apply("API_ONLY");
        ports = env.apply("PORTS");
        turnstileSecretKey = env.apply("TURNSTILE_SECRET_KEY");
        reportMaxBodyMB = env.apply("REPORT_MAX_BODY_MB");
        googleClientID = env.apply("GOOGLE_CLIENT_ID");
        googleClientSecret = env.apply("GOOGLE_CLIENT_SECRET");
        gitHubClientID = env.apply("GITHUB_CLIENT_ID");
        gitHubClientSecret = env.apply("GITHUB_CLIENT_SECRET");
        oauthSessionSecret = env.apply("OAUTH_SESSION_SECRET");
        oidcClientID = env.apply("OIDC_CLIENT_ID");
        oidcClientSecret = env.apply("OIDC_CLIENT_SECRET");
        oidcDiscoveryURL = env.apply("OIDC_DISCOVERY_URL");
        oidcDisplayName = env.apply("OIDC_DISPLAY_NAME");
        oidcAutoCreateUsers = env.apply("OIDC_AUTO_CREATE_USERS");
        oidcOrgClaim = env.apply("OIDC_ORG_CLAIM");
        oidcExtraScopes = env.apply("OIDC_EXTRA_SCOPES");
        oidcRoleClaim = env.apply("OIDC_ROLE_CLAIM");
        oidcRoleMap = env.apply("OIDC_ROLE_MAP");
        oidcAuthURL = env.apply("OIDC_AUTH_URL");
        oidcTokenURL = env.apply("OIDC_TOKEN_URL");
        oidcUserInfoURL = env.apply("OIDC_USER_INFO_URL");
        disablePasswordLogin = env.apply("DISABLE_PASSWORD_LOGIN");
    }

    /** Loads from the process environment and ./.env (see {@link Env}). */
    public static Config fromEnv(Storage storage) {
        return new Config(storage, Env::get);
    }

    /** DB_TYPE's default is {@code sqlite} in the SQLite builds and empty (PostgreSQL) in the pg build. */
    private static String dbTypeFrom(String value, Storage storage) {
        if (!value.isEmpty()) {
            return value;
        }
        return storage == Storage.PGCH ? "" : "sqlite";
    }

    /** {@code PollSeconds}: a poll interval with a 5-second floor; empty or invalid values fall back. */
    public static Duration pollSeconds(String value, int defaultSeconds) {
        int seconds = defaultSeconds;
        if (value != null && !value.isEmpty()) {
            try {
                int parsed = Integer.parseInt(value);
                if (parsed >= 5) {
                    seconds = parsed;
                }
            } catch (NumberFormatException ignored) {
                // default
            }
        }
        return Duration.ofSeconds(seconds);
    }

    /** {@code OpampHeartbeatSeconds}: clamped to [60, 86400], default 300. */
    public long opampHeartbeatSeconds() {
        long seconds = 300;
        if (!opampPollSeconds.isEmpty()) {
            try {
                seconds = Math.min(Math.max(Long.parseLong(opampPollSeconds), 60), 86400);
            } catch (NumberFormatException ignored) {
                // default
            }
        }
        return seconds;
    }

    private static final long MAX_CONFIGURABLE_MB = 1 << 20;

    /** {@code SizeMB}: a size in MB (1..1048576), returned in bytes. */
    public static long sizeMB(String value, int defaultMB) {
        long mb = defaultMB;
        try {
            long parsed = Long.parseLong(value == null ? "" : value.trim());
            if (parsed > 0 && parsed <= MAX_CONFIGURABLE_MB) {
                mb = parsed;
            }
        } catch (NumberFormatException ignored) {
            // default
        }
        return mb * 1024 * 1024;
    }

    /** {@code parsePositiveInt} in run.go. */
    public static int positiveInt(String s, int def) {
        s = s == null ? "" : s.trim();
        if (s.isEmpty()) {
            return def;
        }
        try {
            int v = Integer.parseInt(s);
            return v < 1 ? def : v;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public boolean passwordLoginDisabled() {
        return disablePasswordLogin.equals("true");
    }

    public boolean cloudMode() {
        return cloudMode.equals("true");
    }

    public boolean apiOnlyMode() {
        return apiOnly.equals("true");
    }

    /** {@code TrustedProxyList}: loopback by default, everything for {@code *}. */
    public List<String> trustedProxyList() {
        String raw = trustedProxies.trim();
        if (raw.isEmpty()) {
            return List.of("127.0.0.1", "::1");
        }
        if (raw.equals("*")) {
            return List.of("0.0.0.0/0", "::/0");
        }
        List<String> out = new ArrayList<>();
        for (String p : raw.split(",")) {
            p = p.trim();
            if (!p.isEmpty()) {
                out.add(p);
            }
        }
        return out;
    }

    public boolean twilioEnabled() {
        return !twilioAccountSID.isEmpty() && !twilioAuthToken.isEmpty()
                && (!twilioFromNumber.isEmpty() || !twilioMessagingServiceSID.isEmpty());
    }

    static final String DEV_BASE_URL = "http://localhost:5173";

    /** APP_BASE_URL without surrounding whitespace or a trailing slash; empty when unset. */
    public String publicBaseUrl() {
        String s = appBaseURL.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** {@link #publicBaseUrl} or the Vite dev origin, for links that must be clickable regardless. */
    public String publicBaseUrlOrDev() {
        String base = publicBaseUrl();
        return base.isEmpty() ? DEV_BASE_URL : base;
    }

    /** {@code models.GetBackendUrl}: APP_BASE_URL verbatim, or the cloud address. */
    public String backendUrl() {
        return appBaseURL.isEmpty() ? "https://cloud.tracewayapp.com" : appBaseURL;
    }

    public boolean isSqliteMain() {
        return storage != Storage.PGCH && dbType.equals("sqlite");
    }
}
