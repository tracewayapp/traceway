package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.models.authserver.DeviceAuthorization;
import com.tracewayapp.traceway.util.AuthTokens;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Logins on another device that wait for a person to approve them (RFC 8628). */
@Repository
public class DeviceAuthorizationRepository {
    private static final String SELECT = """
            SELECT user_code, client_id, status, user_id, interval_seconds, CAST(last_polled_at AS TEXT) AS last_polled_at,
                   CAST(expires_at AS TEXT) AS expires_at, CAST(created_at AS TEXT) AS created_at
            FROM device_authorizations WHERE\s""";

    private final JdbcClient jdbc;

    DeviceAuthorizationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void create(String deviceCode, String userCode, String clientId, int intervalSeconds, Instant expiresAt) {
        jdbc.sql("""
                INSERT INTO device_authorizations (device_code_hash, user_code, client_id, status, interval_seconds, expires_at, created_at)
                VALUES (:hash, :user_code, :client_id, 'pending', :interval, :expires_at, :created_at)""")
                .param("hash", AuthTokens.hash(deviceCode)).param("user_code", userCode).param("client_id", clientId)
                .param("interval", intervalSeconds).param("expires_at", SqlTimes.fixedNano(expiresAt))
                .param("created_at", SqlTimes.fixedNano(Instant.now())).update();
    }

    public Optional<DeviceAuthorization> findByDeviceCode(String deviceCode) {
        return jdbc.sql(SELECT + "device_code_hash = :hash").param("hash", AuthTokens.hash(deviceCode))
                .query(DeviceAuthorization.class).optional();
    }

    /** Case-insensitive: codes are generated and stored in upper case. */
    public Optional<DeviceAuthorization> findByUserCode(String userCode) {
        return jdbc.sql(SELECT + "user_code = :code").param("code", userCode.toUpperCase(Locale.ROOT))
                .query(DeviceAuthorization.class).optional();
    }

    /** Only a pending authorization can be decided; 0 when it was not pending. */
    public int approve(String userCode, int userId) {
        return decide(userCode, "approved", userId);
    }

    public int deny(String userCode) {
        return decide(userCode, "denied", null);
    }

    private int decide(String userCode, String status, Integer userId) {
        return jdbc.sql("""
                UPDATE device_authorizations SET status = :status, user_id = :user_id
                WHERE user_code = :user_code AND status = 'pending'""")
                .param("status", status).param("user_id", userId)
                .param("user_code", userCode.toUpperCase(Locale.ROOT)).update();
    }

    public void markPolled(String deviceCode, Instant polledAt, int intervalSeconds) {
        jdbc.sql("""
                UPDATE device_authorizations SET last_polled_at = :polled, interval_seconds = :interval
                WHERE device_code_hash = :hash""")
                .param("polled", SqlTimes.fixedNano(polledAt)).param("interval", intervalSeconds)
                .param("hash", AuthTokens.hash(deviceCode)).update();
    }

    public int delete(String deviceCode) {
        return jdbc.sql("DELETE FROM device_authorizations WHERE device_code_hash = :hash")
                .param("hash", AuthTokens.hash(deviceCode)).update();
    }

    public int pruneExpired(Instant now) {
        return jdbc.sql("DELETE FROM device_authorizations WHERE expires_at < :cutoff")
                .param("cutoff", SqlTimes.fixedNano(now)).update();
    }
}
