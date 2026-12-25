package com.tracewayapp.traceway.config;

import java.util.List;

/** The services people can sign in with. One without credentials is not offered. */
public record SsoSettings(Client google, Client gitHub, Oidc oidc) {
    /** What a service knows this server by. */
    public record Client(String id, String secret) {
        public boolean isSet() {
            return !id.isEmpty() && !secret.isEmpty();
        }
    }

    /**
     * OpenID Connect.
     *
     * @param discoveryUrl      tells the three endpoints; {@code ""} when they are given one by one
     * @param createUsers       whether a person without an account or an invitation gets an account
     * @param organizationClaim names the organization of such a person
     * @param roleClaim         holds the groups that {@code roleMap}, a JSON object, turns into a role
     */
    public record Oidc(Client client, String discoveryUrl, String authUrl, String tokenUrl, String userInfoUrl, String displayName,
            List<String> extraScopes, boolean createUsers, String organizationClaim, String roleClaim, String roleMap) {
        public boolean isSet() {
            boolean endpoints = !authUrl.isEmpty() && !tokenUrl.isEmpty() && !userInfoUrl.isEmpty();
            return client.isSet() && (!discoveryUrl.isEmpty() || endpoints);
        }
    }

    static SsoSettings of(Variables env) {
        return new SsoSettings(client(env, "GOOGLE"), client(env, "GITHUB"), new Oidc(
                client(env, "OIDC"),
                env.text("OIDC_DISCOVERY_URL"),
                env.text("OIDC_AUTH_URL"),
                env.text("OIDC_TOKEN_URL"),
                env.text("OIDC_USER_INFO_URL"),
                env.text("OIDC_DISPLAY_NAME"),
                env.list("OIDC_EXTRA_SCOPES", ""),
                env.isTrue("OIDC_AUTO_CREATE_USERS"),
                env.text("OIDC_ORG_CLAIM"),
                env.text("OIDC_ROLE_CLAIM"),
                env.text("OIDC_ROLE_MAP")));
    }

    private static Client client(Variables env, String service) {
        return new Client(env.text(service + "_CLIENT_ID"), env.text(service + "_CLIENT_SECRET"));
    }
}
