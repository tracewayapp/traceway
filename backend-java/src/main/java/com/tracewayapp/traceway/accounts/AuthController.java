package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.LoginResponse;
import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.Models.RegisterResponse;
import com.tracewayapp.traceway.accounts.Models.TokenSet;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.auth.Jwt;
import com.tracewayapp.traceway.auth.Passwords;
import com.tracewayapp.traceway.auth.Scopes;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.http.binding.Email;
import com.tracewayapp.traceway.http.binding.Min;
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
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** {@code auth.controller.go}: login, registration, the login bundle and has-organizations. */
@Singleton
public final class AuthController {
    static final String PASSWORD_LOGIN_DISABLED = "Password login is disabled. Please use SSO to sign in.";
    static final Duration ACCESS_TOKEN_TTL = Duration.ofMinutes(15);
    static final Duration REFRESH_TOKEN_TTL = Duration.ofDays(90);



    private final OrganizationRepository organizationRepository;
    private final Config config;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final AccountHooks accountHooks;
    private final InstanceUrl instanceUrl;
    private final ProjectHooks projectHooks;
    private final ProjectCache projectCache;
    private final Jwt jwt;

    @Inject
    AuthController(OrganizationRepository organizationRepository, Config config, UserRepository userRepository,
            ProjectRepository projectRepository, RefreshTokenRepository refreshTokenRepository, AccountHooks accountHooks,
            InstanceUrl instanceUrl, ProjectHooks projectHooks, ProjectCache projectCache, Jwt jwt) {
        this.organizationRepository = organizationRepository;
        this.config = config;
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.accountHooks = accountHooks;
        this.instanceUrl = instanceUrl;
        this.projectHooks = projectHooks;
        this.projectCache = projectCache;
        this.jwt = jwt;
    }

    public record LoginRequest(@Required @Email String email, @Required String password, String scope) {}

    public record RegisterRequest(@Required @Email String email, @Required String name, @Required @Min(8) String password,
                                  @Required String organizationName, @Required String timezone, String projectName,
                                  String framework, String captchaToken) {}

    public void hasOrganizations(Ctx c) {
        c.json(200, GoJson.h("hasOrganizations", organizationRepository.hasOrganizations(Db.tx(c))));
    }

    public void login(Ctx c) {
        if (config.passwordLoginDisabled()) {
            c.json(403, GoJson.error(PASSWORD_LOGIN_DISABLED));
            return;
        }
        LoginRequest request;
        try {
            request = c.bindJson(LoginRequest.class);
        } catch (Binder.BindException e) {
            c.json(401, GoJson.error("Invalid email or password"));
            return;
        }
        Handle tx = Db.tx(c);
        User user = userRepository.findByEmail(tx, request.email()).orElse(null);
        if (user == null || !Passwords.check(request.password(), user.password())) {
            c.json(401, GoJson.error("Invalid email or password"));
            return;
        }
        String token;
        String refresh = "";
        int expiresIn = 0;
        switch (request.scope()) {
            case "" -> token = jwt.generateToken(user.id(), user.email());
            case Scopes.READ, Scopes.WRITE -> {
                TokenSet set = issueTokenSet(tx, user.id(), user.email(), passwordLoginClientId(request.scope()), request.scope());
                token = set.accessToken();
                refresh = set.refreshToken();
                expiresIn = set.expiresIn();
            }
            default -> {
                c.json(400, GoJson.error("Unknown scope"));
                return;
            }
        }
        List<ProjectView> projects = instanceUrl.apply(c, projectRepository.findAllViewsByUserId(tx, user.id()));
        var organizations = organizationRepository.findByUserIdWithRoles(tx, user.id());
        c.json(200, new LoginResponse(token, refresh, expiresIn, user.toResponse(), projects, organizations));
    }

    static String passwordLoginClientId(String scope) {
        return Scopes.WRITE.equals(scope) ? "traceway-cli-write" : "traceway-cli";
    }

    /**
     * {@code authserver.IssueTokenSet}: a 15-minute scoped access JWT and a 90-day refresh token opening a new family.
     */
    public TokenSet issueTokenSet(Handle tx, int userId, String email, String clientId, String scope) {
        return issueTokenSet(tx, userId, email, clientId, scope, UUID.randomUUID().toString());
    }

    /** {@code issueTokenSetWithFamily}: the next tokens of an existing family. */
    public TokenSet issueTokenSet(Handle tx, int userId, String email, String clientId, String scope, String familyId) {
        String s = Scopes.WRITE.equals(scope) ? Scopes.WRITE : Scopes.READ;
        String access = jwt.generateAccessToken(userId, email, s, clientId, ACCESS_TOKEN_TTL);
        String refresh = AuthTokens.opaque("twr_");
        refreshTokenRepository.insert(tx, refresh, familyId, userId, clientId, s,
                Instant.now().plus(REFRESH_TOKEN_TTL));
        return new TokenSet(access, refresh, "Bearer", (int) ACCESS_TOKEN_TTL.toSeconds(), email, s);
    }

    public void register(Ctx c) throws Exception {
        if (config.passwordLoginDisabled()) {
            c.json(403, GoJson.error(PASSWORD_LOGIN_DISABLED));
            return;
        }
        RegisterRequest request;
        try {
            request = c.bindJson(RegisterRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        }
        String captcha = Turnstile.verify(config, request.captchaToken(), c.clientIP());
        if (captcha != null) {
            c.json(400, GoJson.error(captcha));
            return;
        }
        Handle tx = Db.tx(c);
        if (!config.cloudMode() && organizationRepository.hasOrganizations(tx)) {
            c.json(409, GoJson.error("You already have an Organization registered. Please use login."));
            return;
        }
        if (userRepository.emailExists(tx, request.email())) {
            c.json(409, GoJson.error("Email already exists"));
            return;
        }
        String hashed;
        try {
            hashed = Passwords.hash(request.password());
        } catch (IllegalArgumentException e) {
            c.abortWithError(500, e);
            return;
        }
        User user = userRepository.create(tx, request.email(), request.name(), hashed);
        Organization org = organizationRepository.create(tx, request.organizationName(), request.timezone());
        organizationRepository.addUser(tx, org.id(), user.id(), "owner");
        accountHooks.runPostRegistration(c, tx, org, user);

        boolean wantsProject = !request.projectName().isEmpty() || !request.framework().isEmpty();
        if (wantsProject && (request.projectName().isEmpty() || request.framework().isEmpty())) {
            c.json(400, GoJson.error("projectName and framework must be provided together"));
            return;
        }
        Project project = null;
        if (wantsProject) {
            if (!ProjectValidation.VALID_FRAMEWORKS.contains(request.framework())) {
                c.json(400, GoJson.error(ProjectValidation.INVALID_FRAMEWORK));
                return;
            }
            project = projectRepository.createWithOrganization(tx, request.projectName(), request.framework(), org.id());
            projectHooks.populateDashboards(tx, project, user.id());
        }
        String token = jwt.generateToken(user.id(), user.email());
        List<ProjectView> projects = instanceUrl.apply(c, projectRepository.findAllViewsByUserId(tx, user.id()));
        ProjectView created = null;
        if (project != null) {
            Project p = project;
            Db.onCommit(c, () -> projectCache.addProject(p));
            created = instanceUrl.apply(c, List.of(p.view(""))).getFirst();
        }
        var organizations = organizationRepository.findByUserIdWithRoles(tx, user.id());
        c.json(201, new RegisterResponse(token, user.toResponse(), created, projects, organizations));
    }

    public void loginBundle(Ctx c) {
        Handle tx = Db.tx(c);
        int userId = AuthContext.userId(c);
        if (userId == 0) {
            c.abortWithStatus(401);
            return;
        }
        User user = userRepository.findById(tx, userId).orElse(null);
        if (user == null) {
            c.abortWithStatus(401);
            return;
        }
        List<ProjectView> projects = instanceUrl.apply(c, projectRepository.findAllViewsByUserId(tx, user.id()));
        var organizations = organizationRepository.findByUserIdWithRoles(tx, user.id());
        c.json(200, new LoginResponse("", "", 0, user.toResponse(), projects, new ArrayList<>(organizations)));
    }
}
