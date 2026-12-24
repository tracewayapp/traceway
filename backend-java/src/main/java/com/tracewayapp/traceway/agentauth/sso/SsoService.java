package com.tracewayapp.traceway.agentauth.sso;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** {@code services.InitOAuth}: the providers this server has credentials for, and how OIDC accounts are treated. */
@Singleton
final class SsoService {
    private final Map<String, SsoProvider> providers = new LinkedHashMap<>();
    private final SsoSessions sessions;
    private final RoleMapping oidcRoles;

    SsoService(List<SsoProvider> providers, SsoSessions sessions, RoleMapping oidcRoles) {
        providers.forEach(p -> this.providers.put(p.name(), p));
        this.sessions = sessions;
        this.oidcRoles = oidcRoles;
    }

    /** The providers of the configuration; with OIDC that asks its discovery endpoint. */
    @Inject
    SsoService(Config cfg, OAuthSessionRepository repository) {
        this(providers(cfg), new SsoSessions(cfg.oauthSessionSecret.isEmpty() ? cfg.jwtSecret : cfg.oauthSessionSecret,
                cfg.appBaseURL.startsWith("https://"), repository), RoleMapping.parse(cfg.oidcRoleClaim, cfg.oidcRoleMap));
    }

    private static List<SsoProvider> providers(Config cfg) {
        String base = GoStrings.trimRight(cfg.appBaseURL, "/");
        String callback = base + "/api/auth/callback/";
        List<SsoProvider> providers = new ArrayList<>();
        if (!cfg.googleClientID.isEmpty() && !cfg.googleClientSecret.isEmpty()) {
            providers.add(new GoogleProvider(cfg.googleClientID, cfg.googleClientSecret, callback + "google", GoogleProvider.Endpoints.GOOGLE));
        }
        if (!cfg.gitHubClientID.isEmpty() && !cfg.gitHubClientSecret.isEmpty()) {
            providers.add(new GitHubProvider(cfg.gitHubClientID, cfg.gitHubClientSecret, callback + "github", GitHubProvider.Endpoints.GITHUB));
        }
        OidcProvider oidc = oidc(cfg, callback + "oidc");
        if (oidc != null) {
            providers.add(oidc);
        }
        return providers;
    }

    /** Null when OIDC is not configured or its discovery document cannot be read. */
    private static OidcProvider oidc(Config cfg, String callback) {
        boolean manual = !cfg.oidcAuthURL.isEmpty() && !cfg.oidcTokenURL.isEmpty() && !cfg.oidcUserInfoURL.isEmpty();
        if (cfg.oidcClientID.isEmpty() || cfg.oidcClientSecret.isEmpty() || (cfg.oidcDiscoveryURL.isEmpty() && !manual)) {
            return null;
        }
        List<String> scopes = new ArrayList<>(List.of("openid", "email", "profile"));
        for (String scope : cfg.oidcExtraScopes.split(",")) {
            if (!scope.isBlank()) {
                scopes.add(GoStrings.trimSpace(scope));
            }
        }
        try {
            OidcProvider.Endpoints endpoints = cfg.oidcDiscoveryURL.isEmpty()
                    ? OidcProvider.Endpoints.manual(cfg.oidcAuthURL, cfg.oidcTokenURL, cfg.oidcUserInfoURL)
                    : OidcProvider.Endpoints.discover(cfg.oidcDiscoveryURL);
            return new OidcProvider(cfg.oidcClientID, cfg.oidcClientSecret, callback, endpoints, scopes);
        } catch (SsoException e) {
            Log.error("OIDC provider init failed (discovery URL may be unreachable)", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    List<String> names() {
        return List.copyOf(providers.keySet());
    }

    /** Null when unknown or not configured. */
    SsoProvider provider(String name) {
        return providers.get(name);
    }

    SsoSessions sessions() {
        return sessions;
    }

    RoleMapping oidcRoles() {
        return oidcRoles;
    }
}
