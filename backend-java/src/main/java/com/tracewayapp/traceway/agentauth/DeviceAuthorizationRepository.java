package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

/** {@code transactional.DeviceAuthorizationRepository}: pending device logins (RFC 8628). */
interface DeviceAuthorizationRepository {
    static DeviceAuthorizationRepository get() {
        return Repositories.get(DeviceAuthorizationRepository.class);
    }

    void create(Handle tx, String deviceCode, String userCode, String clientId, int intervalSeconds, Instant expiresAt);

    Optional<DeviceAuthorization> findByDeviceCode(Handle h, String deviceCode);

    /** Case-insensitive: codes are generated and stored in upper case. */
    Optional<DeviceAuthorization> findByUserCode(Handle h, String userCode);

    /** Only a pending authorization can be decided; 0 when it was not pending. */
    int approve(Handle tx, String userCode, int userId);

    int deny(Handle tx, String userCode);

    void markPolled(Handle tx, String deviceCode, Instant polledAt, int intervalSeconds);

    int delete(Handle tx, String deviceCode);

    int pruneExpired(Handle tx, Instant now);

    /** {@code models.DeviceAuthorization}; {@code userId} is null until the login is approved. */
    record DeviceAuthorization(String userCode, String clientId, String status, Integer userId, int intervalSeconds,
                               Instant lastPolledAt, Instant expiresAt, Instant createdAt) {}

    /** SQLite and PostgreSQL. */
    final class Sql implements DeviceAuthorizationRepository {
        private static final String SELECT = """
                SELECT user_code, client_id, status, user_id, interval_seconds, CAST(last_polled_at AS TEXT) AS last_polled_at,
                       CAST(expires_at AS TEXT) AS expires_at, CAST(created_at AS TEXT) AS created_at
                FROM device_authorizations WHERE\s""";

        @Override
        public void create(Handle tx, String deviceCode, String userCode, String clientId, int intervalSeconds, Instant expiresAt) {
            tx.createUpdate("""
                            INSERT INTO device_authorizations (device_code_hash, user_code, client_id, status, interval_seconds, expires_at, created_at)
                            VALUES (:hash, :user_code, :client_id, 'pending', :interval, :expires_at, :created_at)""")
                    .bind("hash", AuthTokens.hash(deviceCode)).bind("user_code", userCode).bind("client_id", clientId)
                    .bind("interval", intervalSeconds).bind("expires_at", AuthTokens.formatTime(expiresAt))
                    .bind("created_at", AuthTokens.formatTime(Instant.now())).execute();
        }

        @Override
        public Optional<DeviceAuthorization> findByDeviceCode(Handle h, String deviceCode) {
            return h.createQuery(SELECT + "device_code_hash = :hash").bind("hash", AuthTokens.hash(deviceCode))
                    .mapTo(DeviceAuthorization.class).findFirst();
        }

        @Override
        public Optional<DeviceAuthorization> findByUserCode(Handle h, String userCode) {
            return h.createQuery(SELECT + "user_code = :code").bind("code", userCode.toUpperCase(Locale.ROOT))
                    .mapTo(DeviceAuthorization.class).findFirst();
        }

        @Override
        public int approve(Handle tx, String userCode, int userId) {
            return decide(tx, userCode, "approved", userId);
        }

        @Override
        public int deny(Handle tx, String userCode) {
            return decide(tx, userCode, "denied", null);
        }

        private static int decide(Handle tx, String userCode, String status, Integer userId) {
            return tx.createUpdate("""
                            UPDATE device_authorizations SET status = :status, user_id = :user_id
                            WHERE user_code = :user_code AND status = 'pending'""")
                    .bind("status", status).bind("user_id", userId)
                    .bind("user_code", userCode.toUpperCase(Locale.ROOT)).execute();
        }

        @Override
        public void markPolled(Handle tx, String deviceCode, Instant polledAt, int intervalSeconds) {
            tx.createUpdate("""
                            UPDATE device_authorizations SET last_polled_at = :polled, interval_seconds = :interval
                            WHERE device_code_hash = :hash""")
                    .bind("polled", AuthTokens.formatTime(polledAt)).bind("interval", intervalSeconds)
                    .bind("hash", AuthTokens.hash(deviceCode)).execute();
        }

        @Override
        public int delete(Handle tx, String deviceCode) {
            return tx.createUpdate("DELETE FROM device_authorizations WHERE device_code_hash = :hash")
                    .bind("hash", AuthTokens.hash(deviceCode)).execute();
        }

        @Override
        public int pruneExpired(Handle tx, Instant now) {
            return tx.createUpdate("DELETE FROM device_authorizations WHERE expires_at < :cutoff")
                    .bind("cutoff", AuthTokens.formatTime(now)).execute();
        }
    }
}
