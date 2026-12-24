package com.tracewayapp.traceway.agentauth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.accounts.Models.TokenSet;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.agentauth.DeviceAuthorizationRepository.DeviceAuthorization;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.GoJson;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Instant;

/** {@code device_auth.controller.go}: the device grant, the token endpoint and logout. */
@Singleton
final class DeviceAuthController {
    private final AuthorizationFlow authorizationFlow;
    private final DeviceAuthorizationRepository deviceAuthorizationRepository;
    private final DeviceFlow deviceFlow;
    private final Issuer issuer;
    private final RefreshFlow refreshFlow;
    private final Db db;
    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;

    @Inject
    DeviceAuthController(AuthorizationFlow authorizationFlow, DeviceAuthorizationRepository deviceAuthorizationRepository,
            DeviceFlow deviceFlow, Issuer issuer, RefreshFlow refreshFlow, Db db, UserRepository userRepository,
            OrganizationRepository organizationRepository) {
        this.authorizationFlow = authorizationFlow;
        this.deviceAuthorizationRepository = deviceAuthorizationRepository;
        this.deviceFlow = deviceFlow;
        this.issuer = issuer;
        this.refreshFlow = refreshFlow;
        this.db = db;
        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
    }

    record DecisionRequest(@JsonProperty("user_code") String userCode) {}

    /** {@code models.DeviceLookupResponse}. */
    record LookupResponse(@JsonProperty("user_code") String userCode, String status, String clientName, String scope,
                          Instant requestedAt, Instant expiresAt, Grantee grantee) {}

    /** RFC 6749 section 5.1: nothing that carries a token or device code may be cached, refusals included. */
    static void forbidCaching(Ctx c) {
        c.header("Cache-Control", "no-store");
        c.header("Pragma", "no-cache");
    }

    static void refuse(Ctx c, OAuthError e) {
        c.json(400, GoJson.error(e.code()));
    }

    void authorize(Ctx c) {
        forbidCaching(c);
        try {
            c.json(200, deviceFlow.start(TokenRequest.bindLenient(c).clientId(), issuer.baseUrl(c)));
        } catch (OAuthError e) {
            refuse(c, e);
        }
    }

    void token(Ctx c) {
        forbidCaching(c);
        TokenRequest req = TokenRequest.bind(c);
        if (req == null) {
            c.json(400, GoJson.error(OAuthError.INVALID_REQUEST));
            return;
        }
        try {
            TokenSet tokens = switch (req.grantType()) {
                case "device_code", "urn:ietf:params:oauth:grant-type:device_code" -> deviceFlow.poll(req.deviceCode());
                case "refresh_token" -> refreshFlow.rotate(req.refreshToken());
                case "authorization_code" -> authorizationFlow.redeem(req.clientId(), req.code(), req.codeVerifier(),
                        req.redirectUri(), req.resource(), issuer.baseUrl(c));
                default -> throw new OAuthError("unsupported_grant_type");
            };
            c.json(200, tokens);
        } catch (OAuthError e) {
            refuse(c, e);
        }
    }

    /** Anonymous (the refresh token is the credential), and it never tells whether the token existed. */
    void logout(Ctx c) {
        String refreshToken = TokenRequest.bindLenient(c).refreshToken();
        if (!refreshToken.isEmpty()) {
            refreshFlow.revokeByToken(refreshToken);
        }
        c.json(200, GoJson.h("status", "ok"));
    }

    void lookup(Ctx c) {
        String userCode = c.query("user_code");
        if (userCode.isEmpty()) {
            c.json(400, GoJson.error("user_code is required"));
            return;
        }
        DeviceAuthorization auth = db.main().withHandle(h -> deviceAuthorizationRepository.findByUserCode(h, userCode))
                .orElse(null);
        if (auth == null) {
            c.json(404, GoJson.error("not_found"));
            return;
        }
        if (Instant.now().isAfter(auth.expiresAt())) {
            c.json(410, GoJson.error("expired"));
            return;
        }
        c.json(200, new LookupResponse(auth.userCode(), auth.status(), clientName(auth.clientId()),
                DeviceFlow.scopeOf(auth.clientId()), auth.createdAt(), auth.expiresAt(), Grantee
                .of(userRepository, organizationRepository, db, AuthContext.userId(c))));
    }

    void approve(Ctx c) {
        String userCode = userCode(c);
        if (userCode != null) {
            answer(c, deviceFlow.approve(Db.tx(c), userCode, AuthContext.userId(c)), "approved");
        }
    }

    void deny(Ctx c) {
        String userCode = userCode(c);
        if (userCode != null) {
            answer(c, deviceFlow.deny(Db.tx(c), userCode), "denied");
        }
    }

    private static String userCode(Ctx c) {
        try {
            String userCode = c.bindJson(DecisionRequest.class).userCode();
            if (!userCode.isEmpty()) {
                return userCode;
            }
        } catch (Binder.BindException e) {
            // Answered below like a missing code.
        }
        c.json(400, GoJson.error("user_code is required"));
        return null;
    }

    private static void answer(Ctx c, DeviceFlow.Decision decision, String status) {
        switch (decision) {
            case DONE -> c.json(200, GoJson.h("status", status));
            case NOT_FOUND -> c.json(404, GoJson.error("not_found"));
            case EXPIRED -> c.json(410, GoJson.error("expired"));
        }
    }

    /** The approval page shows this as a trusted name, so an unknown client id is never echoed. */
    static String clientName(String clientId) {
        return switch (clientId) {
            case "traceway-cli", "" -> "Traceway CLI";
            case "traceway-mcp" -> "Traceway MCP";
            case "traceway-cli-write" -> "Traceway Write CLI";
            default -> "An unrecognized application";
        };
    }
}
