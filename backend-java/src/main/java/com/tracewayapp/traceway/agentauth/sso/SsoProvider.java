package com.tracewayapp.traceway.agentauth.sso;

import java.util.Map;

/** One identity provider: where to send the browser, and who came back. */
interface SsoProvider {
    /** The name in the routes: {@code google}, {@code github} or {@code oidc}. */
    String name();

    String authorizationUrl(String state);

    /**
     * Exchanges the callback's code and reads the profile.
     *
     * @param callback the callback's query parameters
     */
    SsoUser fetchUser(Map<String, String> callback) throws SsoException, InterruptedException;

    /**
     * {@code services.OAuthEmailVerified}: whether the provider vouches that this person controls the address. A
     * provider that does not say so does not count, since its directory may let a user type any address.
     */
    boolean vouchesForEmail(SsoUser user);
}
