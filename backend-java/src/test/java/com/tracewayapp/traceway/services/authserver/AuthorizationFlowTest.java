package com.tracewayapp.traceway.services.authserver;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthorizationFlowTest {
    @ParameterizedTest
    @ValueSource(strings = {"http://evil.example.com/cb", "https://app.example.com/cb#frag", "/callback", "", "javascript:alert(1)",
            "data:text/html,x", "vbscript:msgbox(1)", "file:///etc/passwd", "blob:https://evil.example.com/x", "about:blank"})
    void refusesUnsafeRedirectUris(String uri) {
        String problem = RedirectUris.problem(uri);
        assertTrue(problem != null && !problem.isEmpty(), uri);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://claude.ai/api/mcp/auth_callback", "http://localhost:3000/cb", "http://127.0.0.1:8123/callback",
            "http://[::1]:9/cb", "cursor://anysphere.cursor-mcp/callback"})
    void acceptsClientRedirectUris(String uri) {
        String problem = RedirectUris.problem(uri);
        assertTrue(problem == null || problem.isEmpty(), problem);
    }

    @Test
    void loopbackPortsAreFlexible() {
        List<String> registered = List.of("http://127.0.0.1:8123/callback", "https://app.example.com/cb");
        assertTrue(RedirectUris.isRegistered(registered, "http://127.0.0.1:55001/callback"));
        assertTrue(RedirectUris.isRegistered(registered, "https://app.example.com/cb"));
        assertFalse(RedirectUris.isRegistered(registered, "http://127.0.0.1:55001/other"));
        assertFalse(RedirectUris.isRegistered(registered, "https://app.example.com:444/cb"));
    }

    @ParameterizedTest
    @CsvSource({
            "'', https://traceway.example.com, true",
            "https://traceway.example.com/mcp, https://traceway.example.com, true",
            "https://traceway.example.com:443/mcp, https://traceway.example.com, true",
            "https://traceway.example.com/mcp, https://traceway.example.com:443, true",
            "http://localhost:80/mcp, http://localhost, true",
            "https://traceway.example.com:8443/mcp, https://traceway.example.com:8443, true",
            "https://traceway.example.com:8443/mcp, https://traceway.example.com, false",
            "https://evil.example.com/mcp, https://traceway.example.com, false",
            "http://traceway.example.com/mcp, https://traceway.example.com, false"})
    void resourceMustBeThisServer(String resource, String issuer, boolean ok) {
        if (ok) {
            assertDoesNotThrow(() -> AuthorizationFlow.requireOwnResource(resource, issuer));
        } else {
            assertNotNull(assertThrows(OAuthError.class, () -> AuthorizationFlow.requireOwnResource(resource, issuer)).getMessage());
        }
    }

    @Test
    void verifiesTheRfc7636Example() {
        String verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
        assertTrue(AuthorizationFlow.verifierMatches("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", verifier));
        assertFalse(AuthorizationFlow.verifierMatches("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", verifier.replace('d', 'e')));
    }

    @Test
    void redirectKeepsTheClientsQuery() {
        assertEquals("https://a/cb?z=1&code=x&state=s+1", RedirectUris.withAnswer("https://a/cb?z=1", "code", "x", "s 1"));
    }
}
