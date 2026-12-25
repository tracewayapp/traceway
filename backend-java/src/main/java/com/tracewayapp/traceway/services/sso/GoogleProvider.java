package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.util.UrlText;
import java.util.List;
import java.util.Map;

/** Sign in with Google (userinfo v2). */
final class GoogleProvider implements SsoProvider {
    record Endpoints(String authorization, String token, String profile) {
        static final Endpoints GOOGLE = new Endpoints("https://accounts.google.com/o/oauth2/auth",
                "https://oauth2.googleapis.com/token", "https://www.googleapis.com/oauth2/v2/userinfo");
    }

    private final OAuth2Client client;
    private final Endpoints endpoints;

    GoogleProvider(String clientId, String clientSecret, String redirectUri, Endpoints endpoints) {
        this.endpoints = endpoints;
        this.client = new OAuth2Client(clientId, clientSecret, redirectUri, endpoints.authorization(), endpoints.token(),
                List.of("email", "profile"));
    }

    @Override
    public String name() {
        return "google";
    }

    @Override
    public String authorizationUrl(String state) {
        return client.authorizationUrl(state, Map.of("access_type", "offline"));
    }

    @Override
    public SsoUser fetchUser(Map<String, String> callback) throws SsoException {
        String token = client.exchange(callback.getOrDefault("code", ""), Map.of()).accessToken();
        Map<String, Object> profile = ProviderHttp.object(
                ProviderHttp.get(endpoints.profile() + "?access_token=" + UrlText.queryEscape(token), ""));
        String name = ProviderHttp.string(profile, "name");
        return new SsoUser(ProviderHttp.string(profile, "id"), ProviderHttp.string(profile, "email"), name, name,
                ProviderHttp.string(profile, "picture"), profile);
    }

    @Override
    public boolean vouchesForEmail(SsoUser user) {
        return user.claimIsTrue("verified_email") || user.claimIsTrue("email_verified");
    }
}
