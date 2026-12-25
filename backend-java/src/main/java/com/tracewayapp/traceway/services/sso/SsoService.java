package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.accounts.RegisterResponse;
import com.tracewayapp.traceway.dto.sso.SignInOptionsResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.NewOrganization;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.security.Jwt;
import com.tracewayapp.traceway.services.accounts.RegistrationService;
import com.tracewayapp.traceway.util.AuthTokens;
import com.tracewayapp.traceway.util.UrlText;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Signing in through GitHub, Google or an OpenID Connect provider. */
@Service
public class SsoService {
    public static final String SESSION_COOKIE = SsoSessions.COOKIE;
    /** How long a person may take at the provider. */
    public static final Duration SESSION_LIFETIME = SsoSessions.LIFETIME;
    private static final int STATE_BYTES = 64;

    private final Config config;
    private final SsoProviders providers;
    private final SsoSessions sessions;
    private final SsoAccounts accounts;
    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;
    private final RegistrationService registrationService;
    private final Jwt jwt;

    SsoService(Config config, SsoProviders providers, SsoSessions sessions, SsoAccounts accounts, UserRepository userRepository,
            OrganizationRepository organizationRepository, RegistrationService registrationService, Jwt jwt) {
        this.config = config;
        this.providers = providers;
        this.sessions = sessions;
        this.accounts = accounts;
        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
        this.registrationService = registrationService;
        this.jwt = jwt;
    }

    /**
     * A sign-in that has started.
     *
     * @param location where the provider asks the person
     * @param session  what the browser has to send along when it comes back
     */
    public record Started(String location, String session) {}

    /**
     * A sign-in that is over.
     *
     * @param location    the page that takes the token, or the login page with the error
     * @param sessionOver whether the browser can forget its session
     */
    public record Finished(String location, boolean sessionOver) {}

    public SignInOptionsResponse options() {
        String oidcName = config.sso().oidc().displayName();
        return new SignInOptionsResponse(providers.names(),
                oidcName.isEmpty() ? Map.of() : Map.of("oidc", oidcName),
                config.security().passwordLogin());
    }

    /**
     * @param state   what the provider is to send back, {@code ""} for a random one
     * @param session what the browser holds of earlier sign-ins
     */
    public Started start(String providerName, String state, String session) {
        SsoProvider provider = providers.find(providerName).orElseThrow(() -> ApiException.badRequest("Unknown OAuth provider"));
        String expected = state.isEmpty() ? Base64.getUrlEncoder().encodeToString(AuthTokens.randomBytes(STATE_BYTES)) : state;
        String address = provider.authorizationUrl(expected);
        return new Started(address, sessions.remember(session, provider.name(), address));
    }

    /** @param answer the parameters the provider sent the browser back with */
    public Finished finish(String providerName, Map<String, String> answer, String session) {
        SsoProvider provider = providers.find(providerName).orElse(null);
        // Without a code the provider reports a refusal, such as a cancelled consent, or someone opened the address.
        if (provider == null || answer.getOrDefault("code", "").isEmpty()) {
            return new Finished(loginPage("oauth_failed"), false);
        }
        Optional<String> expected = sessions.take(session, provider.name());
        if (expected.isEmpty()) {
            return new Finished(loginPage("oauth_failed"), false);
        }
        SsoUser person;
        try {
            if (!expected.get().equals(answer.get("state"))) {
                throw new SsoException("state token mismatch");
            }
            person = provider.fetchUser(answer);
        } catch (SsoException e) {
            Log.error("OAuth complete failed (provider=" + provider.name() + ")", e);
            return new Finished(loginPage("oauth_failed"), true);
        }
        if (person.email().isEmpty()) {
            return new Finished(loginPage("oauth_no_email"), true);
        }
        String location = accounts.signIn(provider, person).map(this::tokenPage).orElseGet(() -> loginPage("invite_required"));
        return new Finished(location, true);
    }

    private String loginPage(String error) {
        return page("/login?error=" + error);
    }

    private String tokenPage(SsoAccounts.Login login) {
        String token = jwt.generateToken(login.user().id(), login.user().email());
        return page("/auth/callback#token=" + UrlText.queryEscape(token) + "&needsSetup=" + login.needsSetup());
    }

    private String page(String path) {
        return config.server().baseUrl() + path;
    }

    /** Creates the organization of an account that signed in without one. */
    @Transactional
    public RegisterResponse finishSetup(int userId, NewOrganization organization, String backendUrl) {
        RegistrationService.checkProject(organization);
        User user = userRepository.findById(userId).orElseThrow(() -> ApiException.empty(401));
        if (!organizationRepository.findByUserIdWithRoles(userId).isEmpty()) {
            throw ApiException.conflict("Setup already complete");
        }
        if (!config.cloudMode() && organizationRepository.hasOrganizations()) {
            throw ApiException.conflict("An organization already exists. Please ask an admin to invite you.");
        }
        return registrationService.setUp(user, organization, backendUrl);
    }
}
