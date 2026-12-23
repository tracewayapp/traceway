package com.tracewayapp.traceway.agentauth.sso;

import com.fasterxml.jackson.core.type.TypeReference;
import com.tracewayapp.traceway.json.GoJson;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Sign in with GitHub. */
final class GitHubProvider implements SsoProvider {
    record Endpoints(String authorization, String token, String profile, String emails) {
        static final Endpoints GITHUB = new Endpoints("https://github.com/login/oauth/authorize",
                "https://github.com/login/oauth/access_token", "https://api.github.com/user", "https://api.github.com/user/emails");
    }

    record Email(String email, boolean primary, boolean verified) {}

    private final OAuth2Client client;
    private final Endpoints endpoints;

    GitHubProvider(String clientId, String clientSecret, String redirectUri, Endpoints endpoints) {
        this.endpoints = endpoints;
        this.client = new OAuth2Client(clientId, clientSecret, redirectUri, endpoints.authorization(), endpoints.token(), List.of("user:email"));
    }

    @Override
    public String name() {
        return "github";
    }

    @Override
    public String authorizationUrl(String state) {
        return client.authorizationUrl(state, Map.of());
    }

    @Override
    public SsoUser fetchUser(Map<String, String> callback) throws SsoException, InterruptedException {
        String token = client.exchange(callback.getOrDefault("code", ""), Map.of()).accessToken();
        Map<String, Object> profile = ProviderHttp.object(ProviderHttp.get(endpoints.profile(), token));
        String id = profile.get("id") instanceof Number n ? Long.toString(n.longValue()) : "0";
        String email = ProviderHttp.string(profile, "email");
        return new SsoUser(id, email.isEmpty() ? primaryEmail(token) : email, ProviderHttp.string(profile, "name"),
                ProviderHttp.string(profile, "login"), ProviderHttp.string(profile, "avatar_url"), profile);
    }

    /** For an account that keeps its address off its public profile. */
    private String primaryEmail(String token) throws SsoException, InterruptedException {
        byte[] body = ProviderHttp.get(endpoints.emails(), token);
        try {
            for (Email e : GoJson.decode(body, new TypeReference<List<Email>>() {})) {
                if (e.primary() && e.verified()) {
                    return e.email();
                }
            }
        } catch (IOException e) {
            throw new SsoException("GitHub's email list is not readable: " + e.getMessage(), e);
        }
        throw new SsoException("the user does not have a verified, primary email address on GitHub");
    }

    /** GitHub only returns verified addresses. */
    @Override
    public boolean vouchesForEmail(SsoUser user) {
        return true;
    }
}
