package com.tracewayapp.traceway.agentauth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.accounts.AuthController;
import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.accounts.Models.TokenSet;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.agentauth.DeviceAuthorizationRepository.DeviceAuthorization;
import com.tracewayapp.traceway.auth.Scopes;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.JdbiException;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * {@code authserver/device.go}: the RFC 8628 device grant. Polling opens its own transactions, because its normal
 * answers are 400s and what they record must still commit.
 */
@Singleton
final class DeviceFlow {
    static final Duration CODE_TTL = Duration.ofMinutes(10);
    static final int POLL_INTERVAL_SECONDS = 5;
    private static final String USER_CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final String DEFAULT_CLIENT = "traceway-cli";

    /**
     * Only first-party clients may start the flow, because the approval screen shows their name as a trusted party.
     * The client fixes the scope, so a read install can never be upgraded by asking for more.
     */
    private static final Map<String, String> CLIENT_SCOPES = Map.of(
            DEFAULT_CLIENT, Scopes.READ,
            "traceway-mcp", Scopes.READ,
            "traceway-cli-write", Scopes.WRITE);

    private final DeviceAuthorizationRepository deviceAuthorizationRepository;
    private final UserRepository userRepository;
    private final Db db;
    private final AuthController authController;

    @Inject
    DeviceFlow(DeviceAuthorizationRepository deviceAuthorizationRepository, UserRepository userRepository, Db db,
            AuthController authController) {
        this.deviceAuthorizationRepository = deviceAuthorizationRepository;
        this.userRepository = userRepository;
        this.db = db;
        this.authController = authController;
    }

    /** {@code models.DeviceAuthorizeResponse}. */
    record Authorization(@JsonProperty("device_code") String deviceCode,
                         @JsonProperty("user_code") String userCode,
                         @JsonProperty("verification_uri") String verificationUri,
                         @JsonProperty("verification_uri_complete") String verificationUriComplete,
                         @JsonProperty("expires_in") int expiresIn,
                         int interval) {}

    enum Decision { DONE, NOT_FOUND, EXPIRED }

    static String scopeOf(String clientId) {
        return CLIENT_SCOPES.getOrDefault(clientId.isEmpty() ? DEFAULT_CLIENT : clientId, Scopes.READ);
    }

    static String newUserCode() {
        StringBuilder code = new StringBuilder(9);
        for (byte b : AuthTokens.randomBytes(8)) {
            if (code.length() == 4) {
                code.append('-');
            }
            code.append(USER_CODE_ALPHABET.charAt((b & 0xff) % USER_CODE_ALPHABET.length()));
        }
        return code.toString();
    }

    Authorization start(String requestedClient, String issuer) throws OAuthError {
        String clientId = requestedClient.isEmpty() ? DEFAULT_CLIENT : requestedClient;
        if (!CLIENT_SCOPES.containsKey(clientId)) {
            throw new OAuthError(OAuthError.INVALID_CLIENT);
        }
        String deviceCode = AuthTokens.opaque("");
        String userCode = newUserCode();
        db.transaction(tx -> {
            // The endpoint is anonymous: pruning here bounds the table to what one code lifetime can add.
            deviceAuthorizationRepository.pruneExpired(tx, Instant.now());
            deviceAuthorizationRepository.create(tx, deviceCode, userCode, clientId, POLL_INTERVAL_SECONDS, Instant.now()
                    .plus(CODE_TTL));
            return null;
        });
        String verificationUri = issuer + "/device";
        return new Authorization(deviceCode, userCode, verificationUri, verificationUri + "?user_code=" + userCode,
                (int) CODE_TTL.toSeconds(), POLL_INTERVAL_SECONDS);
    }

    TokenSet poll(String deviceCode) throws OAuthError {
        DeviceAuthorization auth = db.main().withHandle(h -> deviceAuthorizationRepository.findByDeviceCode(h, deviceCode))
                .orElse(null);
        if (auth == null || Instant.now().isAfter(auth.expiresAt())) {
            throw new OAuthError(OAuthError.EXPIRED_TOKEN);
        }
        return switch (auth.status()) {
            case "denied" -> throw new OAuthError(OAuthError.ACCESS_DENIED);
            case "approved" -> redeem(deviceCode, auth);
            default -> throw new OAuthError(recordPoll(deviceCode, auth));
        };
    }

    private TokenSet redeem(String deviceCode, DeviceAuthorization auth) throws OAuthError {
        if (auth.userId() == null) {
            throw new OAuthError(OAuthError.ACCESS_DENIED);
        }
        return db.transaction(tx -> {
            // Deleting first makes the code single-use when two polls race.
            if (deviceAuthorizationRepository.delete(tx, deviceCode) == 0) {
                throw new OAuthError(OAuthError.EXPIRED_TOKEN);
            }
            User user = userRepository.findById(tx, auth.userId()).orElse(null);
            if (user == null) {
                throw new OAuthError(OAuthError.ACCESS_DENIED);
            }
            return authController.issueTokenSet(tx, user.id(), user.email(), auth.clientId(), scopeOf(auth.clientId()));
        });
    }

    private String recordPoll(String deviceCode, DeviceAuthorization auth) {
        Instant now = Instant.now();
        boolean tooFast = auth.lastPolledAt() != null && now.isBefore(auth.lastPolledAt().plusSeconds(auth.intervalSeconds()));
        int interval = tooFast ? auth.intervalSeconds() + 5 : auth.intervalSeconds();
        try {
            db.transaction(tx -> {
                deviceAuthorizationRepository.markPolled(tx, deviceCode, now, interval);
                return null;
            });
        } catch (JdbiException e) {
            Log.error("recording a device-code poll", e);
        }
        return tooFast ? OAuthError.SLOW_DOWN : OAuthError.AUTHORIZATION_PENDING;
    }

    Decision approve(Handle tx, String userCode, int userId) {
        return decide(tx, userCode, stored -> deviceAuthorizationRepository.approve(tx, stored, userId));
    }

    Decision deny(Handle tx, String userCode) {
        return decide(tx, userCode, stored -> deviceAuthorizationRepository.deny(tx, stored));
    }

    private interface Update {
        int apply(String storedUserCode);
    }

    private Decision decide(Handle tx, String userCode, Update update) {
        DeviceAuthorization auth = deviceAuthorizationRepository.findByUserCode(tx, userCode).orElse(null);
        if (auth == null) {
            return Decision.NOT_FOUND;
        }
        if (Instant.now().isAfter(auth.expiresAt())) {
            return Decision.EXPIRED;
        }
        return update.apply(auth.userCode()) == 0 ? Decision.NOT_FOUND : Decision.DONE;
    }
}
