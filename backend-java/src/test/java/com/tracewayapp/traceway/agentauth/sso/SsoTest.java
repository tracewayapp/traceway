package com.tracewayapp.traceway.agentauth.sso;

import com.sun.net.httpserver.HttpServer;
import com.tracewayapp.traceway.json.GoJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The tables of {@code oauth_service_test.go}, and the providers against a server on this machine. */
class SsoTest {
    private static final RoleMapping KEYCLOAK = new RoleMapping("realm_access.roles",
            Map.of("kc-admin", "admin", "kc-user", "user", "kc-readonly", "readonly"));

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void answer(String path, int status, String contentType, String body) {
        server.createContext(path, exchange -> {
            String sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(exchange.getRequestURI() + " " + Optional.ofNullable(exchange.getRequestHeaders().getFirst("Authorization")).orElse("-") + " " + sent);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    @Test
    void followsDottedClaims() {
        assertEquals("admin", RoleMapping.claim(Map.of("role", "admin"), "role"));
        assertEquals(List.of("a", "b"), RoleMapping.claim(Map.of("realm_access", Map.of("roles", List.of("a", "b"))), "realm_access.roles"));
        assertNull(RoleMapping.claim(Map.of("a", Map.of()), "a.b.c"));
        assertNull(RoleMapping.claim(Map.of("a", "string"), "a.b"));
        assertNull(RoleMapping.claim(Map.of(), "groups"));
    }

    @Test
    void readsStringClaims() {
        assertEquals(List.of("admin"), RoleMapping.strings("admin"));
        assertEquals(List.of("admin", "readonly"), RoleMapping.strings(Arrays.asList("admin", 42, null, "readonly")));
        assertEquals(List.of(), RoleMapping.strings(null));
        assertEquals(List.of(), RoleMapping.strings(Map.of("x", "y")));
    }

    @Test
    void strongestMappedRoleWins() {
        assertEquals("admin", KEYCLOAK.resolve(Map.of("realm_access", Map.of("roles", List.of("kc-readonly", "kc-admin", "kc-user")))));
        assertEquals("readonly", KEYCLOAK.resolve(Map.of("realm_access", Map.of("roles", List.of("kc-readonly")))));
        assertEquals("", KEYCLOAK.resolve(Map.of("realm_access", Map.of("roles", List.of("other")))));
        assertEquals("", KEYCLOAK.resolve(Map.of()));
        assertEquals("admin", new RoleMapping("groups", Map.of("/admins", "admin", "/users", "user")).resolve(Map.of("groups", List.of("/admins", "/users"))));
    }

    @Test
    void roleMappingNeedsBothSettings() {
        assertTrue(RoleMapping.parse("groups", "{\"a\":\"admin\"}").enabled());
        assertFalse(RoleMapping.parse("groups", "").enabled());
        assertFalse(RoleMapping.parse("", "{\"a\":\"admin\"}").enabled());
        assertFalse(RoleMapping.parse("groups", "{not json").enabled());
    }

    @ParameterizedTest
    @CsvSource({"https://keycloak.example.com/realms/myrealm/protocol/openid-connect/auth, https://keycloak.example.com",
            "http://localhost:8080/auth, http://localhost:8080", "https://example.com, https://example.com", "not-a-url, not-a-url"})
    void issuerOfManualEndpoints(String url, String origin) {
        assertEquals(origin, OidcProvider.origin(url));
    }

    private static SsoUser user(Map<String, Object> claims) {
        return new SsoUser("1", "a@example.com", "", "", "", claims);
    }

    @Test
    void verifiedEmailClaims() {
        SsoProvider google = new GoogleProvider("id", "s", "r", GoogleProvider.Endpoints.GOOGLE);
        SsoProvider github = new GitHubProvider("id", "s", "r", GitHubProvider.Endpoints.GITHUB);
        SsoProvider oidc = new OidcProvider("id", "s", "r", OidcProvider.Endpoints.manual("a", "b", "c"), List.of("openid"));
        assertTrue(github.vouchesForEmail(user(Map.of())));
        assertTrue(google.vouchesForEmail(user(Map.of("verified_email", true))));
        assertFalse(google.vouchesForEmail(user(Map.of("verified_email", false))));
        assertFalse(google.vouchesForEmail(user(Map.of())));
        assertTrue(oidc.vouchesForEmail(user(Map.of("email_verified", true))));
        assertTrue(oidc.vouchesForEmail(user(Map.of("email_verified", "true"))));
        assertFalse(oidc.vouchesForEmail(user(Map.of("email_verified", "false"))));
        assertFalse(oidc.vouchesForEmail(user(Map.of())));
    }

    @Test
    void sealedValuesAreBoundToTheirPurpose() {
        Sealer sealer = new Sealer("secret");
        String sealed = sealer.seal("cookie", "text");
        assertEquals(Optional.of("text"), sealer.open("cookie", sealed));
        assertEquals(Optional.empty(), sealer.open("session", sealed));
        assertEquals(Optional.empty(), new Sealer("other").open("cookie", sealed));
        assertEquals(Optional.empty(), sealer.open("cookie", "!"));
        assertEquals(Optional.empty(), sealer.open("cookie", ""));
    }

    @Test
    void githubReadsThePrimaryAddress() throws Exception {
        answer("/token", 200, "application/x-www-form-urlencoded; charset=utf-8", "access_token=t1&token_type=bearer");
        answer("/user", 200, "application/json", "{\"id\":17,\"login\":\"octo\",\"email\":null,\"name\":\"Octo Cat\",\"avatar_url\":\"https://a/b\"}");
        answer("/emails", 200, "application/json", "[{\"email\":\"x@e.com\",\"primary\":false,\"verified\":true},{\"email\":\"octo@e.com\",\"primary\":true,\"verified\":true}]");
        SsoUser user = new GitHubProvider("id", "sec ret", "https://t/cb",
                new GitHubProvider.Endpoints(base + "/auth", base + "/token", base + "/user", base + "/emails")).fetchUser(Map.of("code", "c1"));
        assertEquals("17", user.id());
        assertEquals("octo@e.com", user.email());
        assertEquals("Octo Cat", user.displayName());
        String basic = Base64.getEncoder().encodeToString("id:sec+ret".getBytes(StandardCharsets.UTF_8));
        assertEquals("/token Basic " + basic + " code=c1&grant_type=authorization_code&redirect_uri=https%3A%2F%2Ft%2Fcb", requests.getFirst());
        assertEquals("/user Bearer t1 ", requests.get(1));
    }

    @Test
    void googleRedirectAndProfile() throws Exception {
        answer("/token", 200, "application/json", "{\"access_token\":\"t 1\",\"expires_in\":3600}");
        answer("/me", 200, "application/json", "{\"id\":\"9\",\"email\":\"g@e.com\",\"verified_email\":true,\"name\":\"G\"}");
        GoogleProvider google = new GoogleProvider("id", "secret", "https://t/cb", new GoogleProvider.Endpoints(base + "/auth", base + "/token", base + "/me"));
        assertEquals(base + "/auth?access_type=offline&client_id=id&redirect_uri=https%3A%2F%2Ft%2Fcb&response_type=code&scope=email+profile&state=s",
                google.authorizationUrl("s"));
        SsoUser user = google.fetchUser(Map.of("code", "c"));
        assertEquals("g@e.com", user.email());
        assertTrue(google.vouchesForEmail(user));
        assertEquals("/me?access_token=t+1 - ", requests.getLast());
    }

    @Test
    void secretMovesToTheBodyWhenTheHeaderIsRefused() throws Exception {
        server.createContext("/token", exchange -> {
            String sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean header = exchange.getRequestHeaders().containsKey("Authorization");
            requests.add((header ? "header " : "body ") + sent);
            byte[] body = (header ? "{\"error\":\"invalid_client\"}" : "{\"access_token\":\"t\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(header ? 401 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        OAuth2Client client = new OAuth2Client("id", "s", "r", base + "/auth", base + "/token", List.of("openid"));
        assertEquals("t", client.exchange("c", Map.of()).accessToken());
        client.exchange("c", Map.of());
        String inBody = "body client_id=id&client_secret=s&code=c&grant_type=authorization_code&redirect_uri=r";
        assertEquals(List.of("header code=c&grant_type=authorization_code&redirect_uri=r", inBody, inBody), requests);
    }

    @Test
    void checksIdTokenClaims() {
        Instant now = Instant.ofEpochSecond(1_000);
        assertThrows(SsoException.class, () -> OidcProvider.validate(Map.of("aud", "other", "iss", "i", "exp", 2000), "id", "i", now));
        assertThrows(SsoException.class, () -> OidcProvider.validate(Map.of("aud", "id", "iss", "x", "exp", 2000), "id", "i", now));
        assertThrows(SsoException.class, () -> OidcProvider.validate(Map.of("aud", "id", "iss", "i", "exp", 989), "id", "i", now));
        assertThrows(SsoException.class, () -> OidcProvider.validate(Map.of("aud", "id", "iss", "i"), "id", "i", now));
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> OidcProvider.validate(Map.of("aud", List.of("a", "id"), "iss", "i", "exp", 991), "id", "i", now));
    }

    @Test
    void oidcRefusesUserInfoOfSomeoneElse() {
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(GoJson.encode(Map.of("aud", "id", "iss", base, "sub", "7",
                "exp", Instant.now().plusSeconds(600).getEpochSecond())));
        answer("/token", 200, "application/json", "{\"access_token\":\"t\",\"id_token\":\"h." + payload + ".s\"}");
        answer("/me", 200, "application/json", "{\"sub\":\"8\",\"email\":\"a@example.com\"}");
        SsoProvider oidc = new OidcProvider("id", "s", "r", OidcProvider.Endpoints.manual(base + "/auth", base + "/token", base + "/me"), List.of("openid"));
        assertThrows(SsoException.class, () -> oidc.fetchUser(Map.of("code", "c")));
    }
}
