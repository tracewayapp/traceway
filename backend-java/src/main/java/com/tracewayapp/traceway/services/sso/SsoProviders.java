package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.config.SsoSettings;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** The identity providers this server has credentials for. */
@Component
class SsoProviders {
    private final Map<String, SsoProvider> byName = new LinkedHashMap<>();

    /** With OpenID Connect this asks the provider's discovery endpoint. */
    SsoProviders(Config config) {
        String callback = config.server().baseUrl() + "/api/auth/callback/";
        SsoSettings settings = config.sso();
        if (settings.google().isSet()) {
            add(new GoogleProvider(settings.google().id(), settings.google().secret(), callback + "google",
                    GoogleProvider.Endpoints.GOOGLE));
        }
        if (settings.gitHub().isSet()) {
            add(new GitHubProvider(settings.gitHub().id(), settings.gitHub().secret(), callback + "github",
                    GitHubProvider.Endpoints.GITHUB));
        }
        if (settings.oidc().isSet()) {
            oidc(settings.oidc(), callback + "oidc").ifPresent(this::add);
        }
    }

    private void add(SsoProvider provider) {
        byName.put(provider.name(), provider);
    }

    /** Empty when the discovery document cannot be read. */
    private static Optional<SsoProvider> oidc(SsoSettings.Oidc settings, String callback) {
        List<String> scopes = new ArrayList<>(List.of("openid", "email", "profile"));
        scopes.addAll(settings.extraScopes());
        try {
            OidcProvider.Endpoints endpoints = settings.discoveryUrl().isEmpty()
                    ? OidcProvider.Endpoints.manual(settings.authUrl(), settings.tokenUrl(), settings.userInfoUrl())
                    : OidcProvider.Endpoints.discover(settings.discoveryUrl());
            return Optional.of(new OidcProvider(settings.client().id(), settings.client().secret(), callback, endpoints, scopes));
        } catch (SsoException e) {
            Log.error("OIDC provider init failed (discovery URL may be unreachable)", e);
            return Optional.empty();
        }
    }

    List<String> names() {
        return List.copyOf(byName.keySet());
    }

    Optional<SsoProvider> find(String name) {
        return Optional.ofNullable(byName.get(name));
    }
}
