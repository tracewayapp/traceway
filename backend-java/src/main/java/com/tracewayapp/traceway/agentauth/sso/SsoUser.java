package com.tracewayapp.traceway.agentauth.sso;

import java.util.Map;

/**
 * Who signed in, with {@code ""} for what the provider left out.
 *
 * @param claims the provider's answer as decoded JSON, for role, organization and verified-email claims
 */
record SsoUser(String id, String email, String name, String nickname, String avatarUrl, Map<String, Object> claims) {
    String displayName() {
        if (!name.isEmpty()) {
            return name;
        }
        return nickname.isEmpty() ? email : nickname;
    }

    /** Some providers send the string {@code "true"}. */
    boolean claimIsTrue(String claim) {
        return switch (claims.get(claim)) {
            case Boolean b -> b;
            case String s -> s.equalsIgnoreCase("true");
            case null, default -> false;
        };
    }
}
