package com.tracewayapp.traceway.config;

import com.tracewayapp.traceway.config.RetentionSettings.Window;
import com.tracewayapp.traceway.config.SyntheticsSettings.BrowserMode;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigTest {
    private static Config config(Map<String, String> environment) {
        return new Config(Storage.SQLITE, name -> environment.getOrDefault(name, ""));
    }

    private static Config config(String name, String value) {
        return config(Map.of(name, value));
    }

    @Test
    void nothingHasToBeSet() {
        Config config = config(Map.of());
        assertEquals(List.of("80", "8082"), config.server().ports());
        assertEquals("", config.server().baseUrl());
        assertEquals("http://localhost:5173", config.server().linkUrl());
        assertEquals(List.of("127.0.0.1", "::1"), config.server().trustedProxies());
        assertEquals(64 << 20, config.server().maxReportBytes());
        assertEquals(300, config.server().heartbeatSeconds());
        assertEquals(new DatabaseSettings.Sqlite("./traceway.db", 512), config.database().sqlite());
        assertFalse(config.database().usesPostgres());
        assertTrue(config.files().areLocal());
        assertTrue(config.security().passwordLogin());
        assertEquals(BrowserMode.OFF, config.synthetics().browserMode());
        assertTrue(config.synthetics().privateTargets());
        assertFalse(config.sso().google().isSet() || config.sso().oidc().isSet() || config.twilio().isSet());
        assertEquals(587, config.smtp().port());
    }

    /** Whatever an operator types into a variable that wants something else, the server starts. */
    @ParameterizedTest
    @EnumSource(Storage.class)
    void whatMakesNoSenseHasTheDefault(Storage storage) {
        Config config = new Config(storage, _ -> "nonsense");
        assertEquals(Duration.ofSeconds(60), config.workers().sloPoll());
        assertEquals(4, config.workers().sloThreads());
        assertEquals(587, config.smtp().port());
        assertFalse(config.smtp().enabled() || config.cloudMode() || config.moveOver().enabled());
    }

    @ParameterizedTest
    @CsvSource({"5, 5", "4, 60", "-1, 60", "3600, 3600", "'', 60"})
    void pollsAtMostEveryFiveSeconds(String value, int seconds) {
        assertEquals(Duration.ofSeconds(seconds), config("SLO_POLL_SECONDS", value).workers().sloPoll());
    }

    @ParameterizedTest
    @CsvSource({"30, 60", "600, 600", "100000, 86400", "often, 300"})
    void aHeartbeatStaysInItsLimits(String value, int seconds) {
        assertEquals(seconds, config("OPAMP_POLL_INTERVAL_SECONDS", value).server().heartbeatSeconds());
    }

    /** DuckDB keeps telemetry as long as the variable of SQLite says, unless it has one of its own. */
    @ParameterizedTest
    @CsvSource(textBlock = """
            '',  '',   30, SQLITE_RETENTION_DAYS
            '',  90,   90, DUCKDB_RETENTION_DAYS
            7,   90,   90, DUCKDB_RETENTION_DAYS
            7,   '',   7,  SQLITE_RETENTION_DAYS
            7,   0,    0,  DUCKDB_RETENTION_DAYS
            '',  abc,  30, DUCKDB_RETENTION_DAYS
            '',  -1,   30, DUCKDB_RETENTION_DAYS
            """)
    void duckDbRetention(String sqliteDays, String duckDbDays, int days, String variable) {
        RetentionSettings retention = config(Map.of("SQLITE_RETENTION_DAYS", sqliteDays, "DUCKDB_RETENTION_DAYS", duckDbDays))
                .retention();
        assertEquals(new Window(days, variable), retention.duckDb());
        assertEquals(sqliteDays.isEmpty() ? 30 : Integer.parseInt(sqliteDays), retention.sqlite().days());
    }

    @ParameterizedTest
    @CsvSource({"' 500 ', 500", "'', 0", "0, 0", "-5, 0", "many, 0"})
    void aRowCapNeedsAPositiveNumber(String value, int rows) {
        assertEquals(rows, config("LOG_RECORDS_MAX_ROWS", value).retention().maxLogRecords());
    }

    @ParameterizedTest
    @CsvSource({"'', 1", "0, 1", "-1, 1", "invalid, 1", "1, 1", "' 4 ', 4", "16, 16", "100, 16"})
    void moveOverWorkers(String value, int workers) {
        assertEquals(workers, config("V2_MOVE_OVER_WORKERS", value).moveOver().workers());
    }

    /** No workers at all is a setting: recordings are dropped. */
    @ParameterizedTest
    @CsvSource({"0, 0", "8, 8", "-1, 32", "'', 32"})
    void recordingUploads(String value, int workers) {
        assertEquals(workers, config("SESSION_RECORDING_UPLOAD_WORKERS", value).workers().recordingUploads());
    }

    @ParameterizedTest
    @CsvSource({"https://t.example, https://t.example", "' https://t.example// ', https://t.example", "https://t.example/sub/, https://t.example/sub"})
    void baseUrlHasNoSlashAtItsEnd(String value, String url) {
        assertEquals(url, config("APP_BASE_URL", value).server().baseUrl());
    }

    @Test
    void trustedProxies() {
        assertEquals(List.of("0.0.0.0/0", "::/0"), config("TRUSTED_PROXIES", " * ").server().trustedProxies());
        assertEquals(List.of("10.0.0.0/8", "::1"), config("TRUSTED_PROXIES", "10.0.0.0/8, ::1,").server().trustedProxies());
    }

    @ParameterizedTest
    @CsvSource({"'', '', https://localhost:8443", "ch:9000, false, http://ch:8123", "ch, '', https://ch:8443", "[::1]:9440, true, https://[::1]:8443"})
    void clickHouseUrlFromItsNativeAddress(String server, String tls, String url) {
        DatabaseSettings.ClickHouse settings = config(Map.of("CLICKHOUSE_SERVER", server, "CLICKHOUSE_TLS", tls)).database().clickHouse();
        assertEquals(url, settings.url());
        assertTrue(settings.urlIsDerived());
        assertEquals("http://proxy", config("CLICKHOUSE_HTTP_URL", "http://proxy").database().clickHouse().url());
    }

    @Test
    void theCloudKeepsMonitorsOutOfItsNetwork() {
        assertFalse(config("CLOUD_MODE", "true").synthetics().privateTargets());
        assertFalse(config("SYNTHETICS_ALLOW_PRIVATE_TARGETS", "false").synthetics().privateTargets());
    }

    @Test
    void oidcNeedsADiscoveryUrlOrEveryEndpoint() {
        Map<String, String> client = Map.of("OIDC_CLIENT_ID", "a", "OIDC_CLIENT_SECRET", "b");
        assertFalse(config(client).sso().oidc().isSet());
        assertTrue(config(with(client, Map.of("OIDC_DISCOVERY_URL", "https://id.example"))).sso().oidc().isSet());
        assertFalse(config(with(client, Map.of("OIDC_AUTH_URL", "x", "OIDC_TOKEN_URL", "x"))).sso().oidc().isSet());
        assertTrue(config(with(client, Map.of("OIDC_AUTH_URL", "x", "OIDC_TOKEN_URL", "x", "OIDC_USER_INFO_URL", "x"))).sso().oidc().isSet());
    }

    private static Map<String, String> with(Map<String, String> some, Map<String, String> more) {
        Map<String, String> all = new HashMap<>(some);
        all.putAll(more);
        return all;
    }

    @Test
    void theSessionSecretIsTheSigningKeyUnlessItIsSet() {
        assertEquals("key", config("JWT_SECRET", "key").security().sessionSecret());
        assertEquals("own", config(Map.of("JWT_SECRET", "key", "OAUTH_SESSION_SECRET", "own")).security().sessionSecret());
    }
}
