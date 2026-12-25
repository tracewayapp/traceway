package com.tracewayapp.traceway.services.authserver;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.dto.authserver.DeviceAuthorizationResponse;
import com.tracewayapp.traceway.dto.authserver.DeviceLookupResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.TokenSet;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.models.authserver.DeviceAuthorization;
import com.tracewayapp.traceway.repositories.transactional.DeviceAuthorizationRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.security.Scopes;
import com.tracewayapp.traceway.services.accounts.TokenIssuer;
import com.tracewayapp.traceway.util.AuthTokens;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.function.ToIntFunction;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The device grant of RFC 8628: a client without a browser shows a code, somebody approves it in the dashboard, and the
 * client gets its tokens by asking until then. Asking is refused most of the time, and what is stored on the way must stay
 * stored, so {@link #poll} runs transactions of its own.
 */
@Service
public class DeviceFlow {
    private static final Duration CODE_LIFETIME = Duration.ofMinutes(10);
    private static final int POLL_INTERVAL_SECONDS = 5;
    /** Without the letters that look like a digit, or like each other. */
    private static final String USER_CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final String DEFAULT_CLIENT = "traceway-cli";

    private record Client(String name, String scope) {}

    /**
     * Only our own clients may start the flow, because the approval page shows their names as trusted ones. The client fixes
     * the scope, so an install that reads can never get more by asking for it.
     */
    private static final Map<String, Client> CLIENTS = Map.of(
            DEFAULT_CLIENT, new Client("Traceway CLI", Scopes.READ),
            "traceway-mcp", new Client("Traceway MCP", Scopes.READ),
            "traceway-cli-write", new Client("Traceway Write CLI", Scopes.WRITE));
    private static final Client UNKNOWN_CLIENT = new Client("An unrecognized application", Scopes.READ);

    private final DeviceAuthorizationRepository deviceAuthorizationRepository;
    private final UserRepository userRepository;
    private final Grantees grantees;
    private final TokenIssuer tokenIssuer;
    private final Issuer issuer;
    private final Db db;

    DeviceFlow(DeviceAuthorizationRepository deviceAuthorizationRepository, UserRepository userRepository, Grantees grantees,
            TokenIssuer tokenIssuer, Issuer issuer, Db db) {
        this.deviceAuthorizationRepository = deviceAuthorizationRepository;
        this.userRepository = userRepository;
        this.grantees = grantees;
        this.tokenIssuer = tokenIssuer;
        this.issuer = issuer;
        this.db = db;
    }

    /** @param clientId {@code ""} for a CLI from before clients had names */
    private static Client client(String clientId) {
        return CLIENTS.getOrDefault(clientId.isEmpty() ? DEFAULT_CLIENT : clientId, UNKNOWN_CLIENT);
    }

    /** @param origin where the request came in */
    @Transactional
    public DeviceAuthorizationResponse start(String requestedClient, String origin) throws OAuthError {
        String clientId = requestedClient.isEmpty() ? DEFAULT_CLIENT : requestedClient;
        if (!CLIENTS.containsKey(clientId)) {
            throw new OAuthError(OAuthError.INVALID_CLIENT);
        }
        String deviceCode = AuthTokens.opaque("");
        String userCode = newUserCode();
        Instant now = Instant.now();
        // The endpoint is anonymous: pruning here bounds the table to what one code lifetime can add.
        deviceAuthorizationRepository.pruneExpired(now);
        deviceAuthorizationRepository.create(deviceCode, userCode, clientId, POLL_INTERVAL_SECONDS, now.plus(CODE_LIFETIME));
        String verificationUri = issuer.of(origin) + "/device";
        return new DeviceAuthorizationResponse(deviceCode, userCode, verificationUri, verificationUri + "?user_code=" + userCode,
                (int) CODE_LIFETIME.toSeconds(), POLL_INTERVAL_SECONDS);
    }

    private static String newUserCode() {
        StringBuilder code = new StringBuilder(9);
        for (byte b : AuthTokens.randomBytes(8)) {
            if (code.length() == 4) {
                code.append('-');
            }
            code.append(USER_CODE_ALPHABET.charAt((b & 0xff) % USER_CODE_ALPHABET.length()));
        }
        return code.toString();
    }

    public TokenSet poll(String deviceCode) throws OAuthError {
        DeviceAuthorization login = deviceAuthorizationRepository.findByDeviceCode(deviceCode)
                .filter(found -> !hasExpired(found)).orElseThrow(() -> new OAuthError(OAuthError.EXPIRED_TOKEN));
        return switch (login.status()) {
            case "denied" -> throw new OAuthError(OAuthError.ACCESS_DENIED);
            case "approved" -> redeem(deviceCode, login);
            default -> throw new OAuthError(recordPoll(deviceCode, login));
        };
    }

    private static boolean hasExpired(DeviceAuthorization login) {
        return Instant.now().isAfter(login.expiresAt());
    }

    private TokenSet redeem(String deviceCode, DeviceAuthorization login) throws OAuthError {
        Integer userId = login.userId();
        if (userId == null) {
            throw new OAuthError(OAuthError.ACCESS_DENIED);
        }
        return db.transaction(() -> {
            // Deleting first makes the code single-use when two polls race.
            if (deviceAuthorizationRepository.delete(deviceCode) == 0) {
                throw new OAuthError(OAuthError.EXPIRED_TOKEN);
            }
            User user = userRepository.findById(userId).orElseThrow(() -> new OAuthError(OAuthError.ACCESS_DENIED));
            return tokenIssuer.issue(user, login.clientId(), client(login.clientId()).scope());
        });
    }

    /** What the client is told while nobody has decided; one that asks too often has to wait longer from now on. */
    private String recordPoll(String deviceCode, DeviceAuthorization login) {
        Instant now = Instant.now();
        boolean tooFast = login.lastPolledAt() != null && now.isBefore(login.lastPolledAt().plusSeconds(login.intervalSeconds()));
        try {
            db.transaction(() -> {
                deviceAuthorizationRepository.markPolled(deviceCode, now, login.intervalSeconds() + (tooFast ? 5 : 0));
                return null;
            });
        } catch (DataAccessException e) {
            Log.error("recording a device-code poll", e);
        }
        return tooFast ? OAuthError.SLOW_DOWN : OAuthError.AUTHORIZATION_PENDING;
    }

    /** The login that waits under a code, for the user who is asked to approve it. */
    @Transactional
    public DeviceLookupResponse lookup(String userCode, int userId) {
        DeviceAuthorization login = waiting(userCode);
        Client client = client(login.clientId());
        return new DeviceLookupResponse(login.userCode(), login.status(), client.name(), client.scope(), login.createdAt(),
                login.expiresAt(), grantees.find(userId));
    }

    @Transactional
    public void approve(String userCode, int userId) {
        decide(userCode, stored -> deviceAuthorizationRepository.approve(stored, userId));
    }

    @Transactional
    public void deny(String userCode) {
        decide(userCode, deviceAuthorizationRepository::deny);
    }

    private void decide(String userCode, ToIntFunction<String> decision) {
        if (decision.applyAsInt(waiting(userCode).userCode()) == 0) {
            throw ApiException.notFound("not_found");
        }
    }

    private DeviceAuthorization waiting(String userCode) {
        if (userCode.isEmpty()) {
            throw ApiException.badRequest("user_code is required");
        }
        DeviceAuthorization login = deviceAuthorizationRepository.findByUserCode(userCode)
                .orElseThrow(() -> ApiException.notFound("not_found"));
        if (hasExpired(login)) {
            throw new ApiException(410, "expired");
        }
        return login;
    }
}
