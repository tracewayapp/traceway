package com.tracewayapp.traceway.agentauth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.accounts.Models.TokenSet;
import com.tracewayapp.traceway.agentauth.DeviceAuthorizationRepository.DeviceAuthorization;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.GoJson;

import java.time.Instant;

/** {@code device_auth.controller.go}: the device grant, the token endpoint and logout. */
final class DeviceAuthController {
    private DeviceAuthController() {}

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

    static void authorize(Ctx c) {
        forbidCaching(c);
        try {
            c.json(200, DeviceFlow.start(TokenRequest.bindLenient(c).clientId(), Issuer.baseUrl(c)));
        } catch (OAuthError e) {
            refuse(c, e);
        }
    }

    static void token(Ctx c) {
        forbidCaching(c);
        TokenRequest req = TokenRequest.bind(c);
        if (req == null) {
            c.json(400, GoJson.error(OAuthError.INVALID_REQUEST));
            return;
        }
        try {
            TokenSet tokens = switch (req.grantType()) {
                case "device_code", "urn:ietf:params:oauth:grant-type:device_code" -> DeviceFlow.poll(req.deviceCode());
                case "refresh_token" -> RefreshFlow.rotate(req.refreshToken());
                case "authorization_code" -> AuthorizationFlow.redeem(req.clientId(), req.code(), req.codeVerifier(),
                        req.redirectUri(), req.resource(), Issuer.baseUrl(c));
                default -> throw new OAuthError("unsupported_grant_type");
            };
            c.json(200, tokens);
        } catch (OAuthError e) {
            refuse(c, e);
        }
    }

    /** Anonymous (the refresh token is the credential), and it never tells whether the token existed. */
    static void logout(Ctx c) {
        String refreshToken = TokenRequest.bindLenient(c).refreshToken();
        if (!refreshToken.isEmpty()) {
            RefreshFlow.revokeByToken(refreshToken);
        }
        c.json(200, GoJson.h("status", "ok"));
    }

    static void lookup(Ctx c) {
        String userCode = c.query("user_code");
        if (userCode.isEmpty()) {
            c.json(400, GoJson.error("user_code is required"));
            return;
        }
        DeviceAuthorization auth = Db.main().withHandle(h -> DeviceAuthorizationRepository.get().findByUserCode(h, userCode)).orElse(null);
        if (auth == null) {
            c.json(404, GoJson.error("not_found"));
            return;
        }
        if (Instant.now().isAfter(auth.expiresAt())) {
            c.json(410, GoJson.error("expired"));
            return;
        }
        c.json(200, new LookupResponse(auth.userCode(), auth.status(), clientName(auth.clientId()),
                DeviceFlow.scopeOf(auth.clientId()), auth.createdAt(), auth.expiresAt(), Grantee.of(AuthContext.userId(c))));
    }

    static void approve(Ctx c) {
        String userCode = userCode(c);
        if (userCode != null) {
            answer(c, DeviceFlow.approve(Db.tx(c), userCode, AuthContext.userId(c)), "approved");
        }
    }

    static void deny(Ctx c) {
        String userCode = userCode(c);
        if (userCode != null) {
            answer(c, DeviceFlow.deny(Db.tx(c), userCode), "denied");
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
