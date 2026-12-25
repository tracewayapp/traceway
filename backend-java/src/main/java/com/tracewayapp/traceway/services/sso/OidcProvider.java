package com.tracewayapp.traceway.services.sso;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Any OpenID Connect provider. The ID token's claims are checked but not its signature: it comes straight from the
 * token endpoint (OpenID Connect Core 3.1.3.7), and hand-set endpoints name no key set to check it with.
 */
final class OidcProvider implements SsoProvider {
    record Endpoints(String issuer, String authorization, String token, String userInfo) {
        /** Reads the provider's discovery document. */
        static Endpoints discover(String discoveryUrl) throws SsoException {
            Map<String, Object> doc = ProviderHttp.object(ProviderHttp.get(discoveryUrl, ""));
            return new Endpoints(ProviderHttp.string(doc, "issuer"), ProviderHttp.string(doc, "authorization_endpoint"),
                    ProviderHttp.string(doc, "token_endpoint"), ProviderHttp.string(doc, "userinfo_endpoint"));
        }

        /** Hand-set endpoints: the issuer is taken to be the origin of the authorization endpoint. */
        static Endpoints manual(String authorization, String token, String userInfo) {
            return new Endpoints(origin(authorization), authorization, token, userInfo);
        }
    }

    private static final Duration CLOCK_SKEW = Duration.ofSeconds(10);

    private final OAuth2Client client;
    private final Endpoints endpoints;

    OidcProvider(String clientId, String clientSecret, String redirectUri, Endpoints endpoints, List<String> scopes) {
        this.endpoints = endpoints;
        this.client = new OAuth2Client(clientId, clientSecret, redirectUri, endpoints.authorization(), endpoints.token(), scopes);
    }

    static String origin(String url) {
        int scheme = url.indexOf("://");
        int path = scheme < 0 ? -1 : url.indexOf('/', scheme + 3);
        return path < 0 ? url : url.substring(0, path);
    }

    @Override
    public String name() {
        return "oidc";
    }

    @Override
    public String authorizationUrl(String state) {
        return client.authorizationUrl(state, Map.of());
    }

    @Override
    public SsoUser fetchUser(Map<String, String> callback) throws SsoException {
        Map<String, String> overrides = new HashMap<>();
        for (String name : List.of("redirect_uri", "code_verifier")) {
            if (!callback.getOrDefault(name, "").isEmpty()) {
                overrides.put(name, callback.get(name));
            }
        }
        OAuth2Client.Token token = client.exchange(callback.getOrDefault("code", ""), overrides);
        Map<String, Object> claims = decode(ProviderHttp.string(token.fields(), "id_token"));
        validate(claims, client.clientId(), endpoints.issuer(), Instant.now());
        if (!endpoints.userInfo().isEmpty()) {
            Map<String, Object> userInfo = ProviderHttp.object(ProviderHttp.get(endpoints.userInfo(), token.accessToken()));
            String subject = ProviderHttp.string(userInfo, "sub");
            if (subject.isEmpty() || !subject.equals(ProviderHttp.string(claims, "sub"))) {
                throw new SsoException("the userinfo response is not about the ID token's subject");
            }
            claims.putAll(userInfo);
        }
        String nickname = ProviderHttp.string(claims, "nickname");
        return new SsoUser(ProviderHttp.string(claims, "sub"), ProviderHttp.string(claims, "email"),
                ProviderHttp.string(claims, "name"),
                nickname.isEmpty() ? ProviderHttp.string(claims, "preferred_username") : nickname,
                ProviderHttp.string(claims, "picture"), claims);
    }

    private static Map<String, Object> decode(String idToken) throws SsoException {
        String[] parts = idToken.split("\\.", -1);
        if (parts.length != 3) {
            throw new SsoException("the provider sent no usable id_token");
        }
        try {
            return new HashMap<>(ProviderHttp.object(Base64.getUrlDecoder().decode(parts[1].getBytes(StandardCharsets.UTF_8))));
        } catch (IllegalArgumentException e) {
            throw new SsoException("the id_token is not base64url", e);
        }
    }

    static void validate(Map<String, Object> claims, String clientId, String issuer, Instant now) throws SsoException {
        Object audience = claims.get("aud");
        if (!clientId.equals(audience) && !(audience instanceof List<?> list && list.contains(clientId))) {
            throw new SsoException("audience in token does not match client key");
        }
        if (!issuer.equals(ProviderHttp.string(claims, "iss"))) {
            throw new SsoException("issuer in token does not match issuer in OpenIDConfig discovery");
        }
        if (!(claims.get("exp") instanceof Number expiry)
                || Instant.ofEpochSecond(expiry.longValue()).plus(CLOCK_SKEW).isBefore(now)) {
            throw new SsoException("user info JWT token is expired");
        }
    }

    @Override
    public boolean vouchesForEmail(SsoUser user) {
        return user.claimIsTrue("email_verified");
    }
}
