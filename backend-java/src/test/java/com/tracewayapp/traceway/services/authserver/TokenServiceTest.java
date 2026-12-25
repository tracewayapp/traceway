package com.tracewayapp.traceway.services.authserver;

import com.tracewayapp.traceway.dto.authserver.ApproveAuthorizationRequest;
import com.tracewayapp.traceway.dto.authserver.DeviceAuthorizationResponse;
import com.tracewayapp.traceway.dto.authserver.RegisterClientRequest;
import com.tracewayapp.traceway.dto.authserver.TokenRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.TokenSet;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What each grant stores has to stay stored when its answer is a refusal. */
@ExtendWith(ClosesDatabases.class)
class TokenServiceTest {
    private static final String ORIGIN = "https://traceway.example";
    private static final String CALLBACK = "https://client.example/callback";
    private static final String VERIFIER = "v".repeat(43);

    private TestServer server;
    private TokenService tokens;
    private DeviceFlow deviceFlow;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of());
        tokens = server.parts.get(TokenService.class);
        deviceFlow = server.parts.get(DeviceFlow.class);
    }

    private static TokenRequest deviceGrant(String deviceCode) {
        return new TokenRequest("device_code", deviceCode, "", "", "", "", "", "");
    }

    private static TokenRequest refreshGrant(String refreshToken) {
        return new TokenRequest("refresh_token", "", refreshToken, "", "", "", "", "");
    }

    private static TokenRequest codeGrant(String clientId, String code, String verifier) {
        return new TokenRequest("authorization_code", "", "", clientId, code, verifier, CALLBACK, "");
    }

    private String refusal(TokenRequest request) {
        return assertThrows(OAuthError.class, () -> tokens.grant(request, ORIGIN)).code();
    }

    private TokenSet login() throws OAuthError {
        DeviceAuthorizationResponse started = deviceFlow.start("", ORIGIN);
        deviceFlow.approve(started.userCode(), server.alice);
        return tokens.grant(deviceGrant(started.deviceCode()), ORIGIN);
    }

    @Test
    void aDeviceGetsItsTokensOnceAfterTheApproval() throws OAuthError {
        DeviceAuthorizationResponse started = deviceFlow.start("traceway-cli-write", ORIGIN);
        assertEquals(ORIGIN + "/device?user_code=" + started.userCode(), started.verificationUriComplete());
        assertEquals("authorization_pending", refusal(deviceGrant(started.deviceCode())));
        assertEquals("slow_down", refusal(deviceGrant(started.deviceCode())), "the first poll was recorded");
        deviceFlow.approve(started.userCode().toLowerCase(), server.alice);
        TokenSet login = tokens.grant(deviceGrant(started.deviceCode()), ORIGIN);
        assertEquals("alice@example.com", login.email());
        assertEquals("traceway:write", login.scope());
        assertEquals("expired_token", refusal(deviceGrant(started.deviceCode())));
    }

    @Test
    void aDeniedDeviceIsTold() throws OAuthError {
        DeviceAuthorizationResponse started = deviceFlow.start("traceway-mcp", ORIGIN);
        deviceFlow.deny(started.userCode());
        assertEquals("access_denied", refusal(deviceGrant(started.deviceCode())));
        assertEquals("invalid_client", assertThrows(OAuthError.class, () -> deviceFlow.start("other", ORIGIN)).code());
        assertEquals(404, assertThrows(ApiException.class, () -> deviceFlow.approve("AAAA-AAAA", server.alice)).status());
    }

    @Test
    void aRefreshTokenThatIsPresentedAgainGetsTheSameAnswer() throws OAuthError {
        TokenSet first = login();
        TokenSet second = tokens.grant(refreshGrant(first.refreshToken()), ORIGIN);
        assertNotEquals(first.refreshToken(), second.refreshToken());
        assertEquals(second, tokens.grant(refreshGrant(first.refreshToken()), ORIGIN), "the client lost the answer");
        assertEquals(1, tokens.connections(server.alice).size());
    }

    @Test
    void aStolenRefreshTokenEndsTheLogin() throws OAuthError {
        TokenSet first = login();
        TokenSet second = tokens.grant(refreshGrant(first.refreshToken()), ORIGIN);
        server.db.main().jdbc()
                .sql("UPDATE refresh_tokens SET used_at = '2020-01-01 00:00:00' WHERE used_at IS NOT NULL").update();
        assertEquals("invalid_grant", refusal(refreshGrant(first.refreshToken())));
        assertEquals("invalid_grant", refusal(refreshGrant(second.refreshToken())), "the refusal kept the revocation");
        assertTrue(tokens.connections(server.alice).isEmpty());
    }

    @Test
    void signingOutEndsTheLogin() throws OAuthError {
        TokenSet login = login();
        tokens.revoke(login.refreshToken());
        tokens.revoke("unknown");
        assertEquals("invalid_grant", refusal(refreshGrant(login.refreshToken())));
    }

    @Test
    void aCodeIsUsedUpByAFailedExchange() throws Exception {
        AuthorizationFlow authorizationFlow = server.parts.get(AuthorizationFlow.class);
        String clientId = authorizationFlow.register(new RegisterClientRequest("Editor", List.of(CALLBACK))).id();
        assertEquals("invalid_grant", refusal(codeGrant(clientId, code(authorizationFlow, clientId), "w".repeat(43))));

        String code = code(authorizationFlow, clientId);
        assertEquals("invalid_grant", refusal(codeGrant(clientId, code, "w".repeat(43))));
        assertEquals("invalid_grant", refusal(codeGrant(clientId, code, VERIFIER)), "the failed exchange used it up");
        String second = code(authorizationFlow, clientId);
        assertEquals("traceway:read", tokens.grant(codeGrant(clientId, second, VERIFIER), ORIGIN).scope());
    }

    private String code(AuthorizationFlow authorizationFlow, String clientId) throws Exception {
        String challenge = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(VERIFIER.getBytes(StandardCharsets.US_ASCII)));
        String target = authorizationFlow.approve(server.alice,
                new ApproveAuthorizationRequest(clientId, CALLBACK, "", challenge, "S256", "", ""), ORIGIN);
        return URI.create(target).getQuery().substring("code=".length());
    }

    @Test
    void otherGrantsAreUnknown() {
        assertEquals("unsupported_grant_type", refusal(TokenRequest.EMPTY));
    }
}
