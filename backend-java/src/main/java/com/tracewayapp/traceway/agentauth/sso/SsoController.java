package com.tracewayapp.traceway.agentauth.sso;

import com.tracewayapp.traceway.accounts.AccountHooks;
import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.accounts.InvitationRepository;
import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.Models.RegisterResponse;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.Models.UserOrganization;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.agentauth.sso.SsoSessions.Session;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.auth.Jwt;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.InstanceUrl;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectCache;
import com.tracewayapp.traceway.projects.ProjectHooks;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.projects.ProjectValidation;
import com.tracewayapp.traceway.projects.ProjectView;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** {@code oauth.controller.go}: signing in through GitHub, Google or an OpenID Connect provider. */
@Singleton
public final class SsoController {
    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;
    private final InvitationRepository invitationRepository;
    private final AccountHooks accountHooks;
    private final ProjectRepository projectRepository;
    private final InstanceUrl instanceUrl;
    private final ProjectHooks projectHooks;
    private final ProjectCache projectCache;
    private final Jwt jwt;
    private final Config config;
    private final SsoService sso;

    @Inject
    SsoController(UserRepository userRepository, OrganizationRepository organizationRepository,
            InvitationRepository invitationRepository, AccountHooks accountHooks, ProjectRepository projectRepository,
            InstanceUrl instanceUrl, ProjectHooks projectHooks, ProjectCache projectCache, Jwt jwt, Config config,
            SsoService sso) {
        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
        this.invitationRepository = invitationRepository;
        this.accountHooks = accountHooks;
        this.projectRepository = projectRepository;
        this.instanceUrl = instanceUrl;
        this.projectHooks = projectHooks;
        this.projectCache = projectCache;
        this.jwt = jwt;
        this.config = config;
        this.sso = sso;
    }

    record ProvidersResponse(List<String> providers, Map<String, String> providerLabels, boolean passwordLoginEnabled) {}

    record FinishSetupRequest(@Required String organizationName, @Required String timezone, String projectName, String framework) {}

    public void listProviders(Ctx c) {
        Map<String, String> labels = config.oidcDisplayName.isEmpty() ? Map.of() : Map.of("oidc", config.oidcDisplayName);
        c.json(200, new ProvidersResponse(sso.names(), labels, !config.passwordLoginDisabled()));
    }

    public void begin(Ctx c) {
        SsoProvider provider = sso.provider(c.param("provider"));
        if (provider == null) {
            c.json(400, GoJson.error("Unknown OAuth provider"));
            return;
        }
        String state = c.query("state");
        if (state.isEmpty()) {
            state = Base64.getUrlEncoder().encodeToString(AuthTokens.randomBytes(64));
        }
        sso.sessions().remember(c, Db.tx(c), provider.name(), state);
        c.redirect(307, provider.authorizationUrl(state));
    }

    public void callback(Ctx c) throws InterruptedException {
        SsoProvider provider = sso.provider(c.param("provider"));
        // Without a code the provider reports a refusal, such as a cancelled consent, or someone opened the address.
        if (provider == null || c.query("code").isEmpty()) {
            redirectToLogin(c, "oauth_failed");
            return;
        }
        Handle tx = Db.tx(c);
        Session session = sso.sessions().find(c, tx).filter(s -> s.states().containsKey(provider.name())).orElse(null);
        if (session == null) {
            redirectToLogin(c, "oauth_failed");
            return;
        }
        sso.sessions().forget(c, tx, session);
        SsoUser person;
        try {
            if (!session.states().get(provider.name()).equals(c.query("state"))) {
                throw new SsoException("state token mismatch");
            }
            person = provider.fetchUser(firstValues(c));
        } catch (SsoException e) {
            Log.error("OAuth complete failed (provider=" + provider.name() + ")", e);
            redirectToLogin(c, "oauth_failed");
            return;
        }
        if (person.email().isEmpty()) {
            redirectToLogin(c, "oauth_no_email");
            return;
        }
        User user = findOrCreateUser(tx, provider, person);
        if (user == null) {
            redirectToLogin(c, "invite_required");
            return;
        }
        // Only an account without a password: whoever registered the address first could still know one.
        if ((user.password() == null || user.password().isEmpty()) && provider.vouchesForEmail(person)) {
            userRepository.markEmailVerified(tx, user.id(), person.email());
        }
        boolean needsSetup = !joinOrganizations(tx, provider, person, user);
        c.redirect(303, appUrl() + "/auth/callback#token=" + GoUrl.queryEscape(jwt
                .generateToken(user.id(), user.email())) + "&needsSetup=" + needsSetup);
    }

    private static Map<String, String> firstValues(Ctx c) {
        Map<String, String> out = new HashMap<>();
        c.queryValues().forEach((k, v) -> out.put(k, v.getFirst()));
        return out;
    }

    private String appUrl() {
        return GoStrings.trimRight(config.appBaseURL, "/");
    }

    private void redirectToLogin(Ctx c, String error) {
        c.redirect(303, appUrl() + "/login?error=" + error);
    }

    private boolean autoCreates(SsoProvider provider) {
        return provider.name().equals("oidc") && config.oidcAutoCreateUsers.equals("true");
    }

    /** The account this login belongs to, linked by address or created; null when the person needs an invitation first. */
    private User findOrCreateUser(Handle tx, SsoProvider provider, SsoUser person) {
        UserRepository users = userRepository;
        User linked = users.findByOAuth(tx, provider.name(), person.id()).orElse(null);
        if (linked != null) {
            return linked;
        }
        User sameAddress = users.findByEmailIgnoreCase(tx, person.email()).orElse(null);
        if (sameAddress != null) {
            users.linkOAuth(tx, sameAddress.id(), provider.name(), person.id(), person.avatarUrl());
            return sameAddress;
        }
        boolean open = config.cloudMode() || autoCreates(provider) || !organizationRepository.hasOrganizations(tx);
        // An invited person who signs in instead of following the emailed link still gets an account, as long as the
        // provider vouches for the address: otherwise anyone who can type an invited address there would get in.
        if (!open && !(provider.vouchesForEmail(person) && hasPendingInvitation(tx, person.email()))) {
            return null;
        }
        return users.createOAuth(tx, person.email(), person.displayName(), provider.name(), person.id(), person.avatarUrl());
    }

    private boolean hasPendingInvitation(Handle tx, String email) {
        Instant now = Instant.now();
        return invitationRepository.findPendingByEmail(tx, email).stream().anyMatch(i -> now.isBefore(i.expiresAt()));
    }

    /** Joins an auto-created account to its organization and applies mapped roles; false when it still has none. */
    private boolean joinOrganizations(Handle tx, SsoProvider provider, SsoUser person, User user) {
        OrganizationRepository organizations = organizationRepository;
        String role = provider.name().equals("oidc") && sso.oidcRoles().enabled() ? sso.oidcRoles().resolve(person.claims()) : "";
        List<UserOrganization> memberships = organizations.findByUserIdWithRoles(tx, user.id());
        if (!memberships.isEmpty()) {
            if (!role.isEmpty()) {
                memberships.stream().filter(m -> !m.role().equals("owner"))
                        .forEach(m -> organizations.updateUserRole(tx, m.id(), user.id(), role));
            }
            return true;
        }
        if (config.cloudMode() || !autoCreates(provider)) {
            return false;
        }
        Organization org = claimedOrganization(tx, person);
        if (org == null) {
            return false;
        }
        organizations.addUser(tx, org.id(), user.id(), role.isEmpty() ? "user" : role);
        return true;
    }

    /** The organization OIDC_ORG_CLAIM names, else the instance's first one. */
    private Organization claimedOrganization(Handle tx, SsoUser person) {
        OrganizationRepository organizations = organizationRepository;
        if (!config.oidcOrgClaim.isEmpty() && person.claims().get(config.oidcOrgClaim) instanceof String name && !name.isEmpty()) {
            Organization named = organizations.findByName(tx, name).orElse(null);
            if (named != null) {
                return named;
            }
        }
        return organizations.findFirst(tx).orElse(null);
    }

    /** Creates the organization, and optionally its first project, of an account that signed in without one. */
    public void finishSetup(Ctx c) throws Exception {
        FinishSetupRequest request;
        try {
            request = c.bindJson(FinishSetupRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        }
        boolean wantsProject = !request.projectName().isEmpty() || !request.framework().isEmpty();
        if (wantsProject && (request.projectName().isEmpty() || request.framework().isEmpty())) {
            c.json(400, GoJson.error("projectName and framework must be provided together"));
            return;
        }
        if (wantsProject && !ProjectValidation.VALID_FRAMEWORKS.contains(request.framework())) {
            c.json(400, GoJson.error(ProjectValidation.INVALID_FRAMEWORK));
            return;
        }
        Handle tx = Db.tx(c);
        User user = userRepository.findById(tx, AuthContext.userId(c)).orElse(null);
        if (user == null) {
            c.abortWithStatus(401);
            return;
        }
        OrganizationRepository organizations = organizationRepository;
        if (!organizations.findByUserIdWithRoles(tx, user.id()).isEmpty()) {
            c.json(409, GoJson.error("Setup already complete"));
            return;
        }
        if (!config.cloudMode() && organizations.hasOrganizations(tx)) {
            c.json(409, GoJson.error("An organization already exists. Please ask an admin to invite you."));
            return;
        }
        Organization org = organizations.create(tx, request.organizationName(), request.timezone());
        organizations.addUser(tx, org.id(), user.id(), "owner");
        accountHooks.runPostRegistration(c, tx, org, user);
        ProjectView created = wantsProject ? createProject(c, tx, request, org, user) : null;
        List<ProjectView> projects = instanceUrl.apply(c, projectRepository.findAllViewsByUserId(tx, user.id()));
        c.json(201, new RegisterResponse(jwt.generateToken(user.id(), user.email()), user.toResponse(), created, projects,
                organizations.findByUserIdWithRoles(tx, user.id())));
    }

    private ProjectView createProject(Ctx c, Handle tx, FinishSetupRequest request, Organization org,
            User user) throws Exception {
        Project project = projectRepository.createWithOrganization(tx, request.projectName(), request.framework(), org.id());
        projectHooks.populateDashboards(tx, project, user.id());
        Db.onCommit(c, () -> projectCache.addProject(project));
        return instanceUrl.apply(c, List.of(project.view(""))).getFirst();
    }
}
