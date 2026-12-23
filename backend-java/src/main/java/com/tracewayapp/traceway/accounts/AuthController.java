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
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** {@code auth.controller.go}: login, registration, the login bundle and has-organizations. */
public final class AuthController {
    private AuthController() {}

    static final String PASSWORD_LOGIN_DISABLED = "Password login is disabled. Please use SSO to sign in.";
    static final Duration ACCESS_TOKEN_TTL = Duration.ofMinutes(15);
    static final Duration REFRESH_TOKEN_TTL = Duration.ofDays(90);

    private static volatile Config config;

    static void init(Config cfg) {
        config = cfg;
    }

    public record LoginRequest(@Required @Email String email, @Required String password, String scope) {}

    public record RegisterRequest(@Required @Email String email, @Required String name, @Required @Min(8) String password,
                                  @Required String organizationName, @Required String timezone, String projectName,
                                  String framework, String captchaToken) {}

    public static void hasOrganizations(Ctx c) {
        c.json(200, GoJson.h("hasOrganizations", OrganizationRepository.get().hasOrganizations(Db.tx(c))));
    }

    public static void login(Ctx c) {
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
        User user = UserRepository.get().findByEmail(tx, request.email()).orElse(null);
        if (user == null || !Passwords.check(request.password(), user.password())) {
            c.json(401, GoJson.error("Invalid email or password"));
            return;
        }
        String token;
        String refresh = "";
        int expiresIn = 0;
        switch (request.scope()) {
            case "" -> token = Jwt.generateToken(user.id(), user.email());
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
        List<ProjectView> projects = InstanceUrl.apply(c, ProjectRepository.get().findAllViewsByUserId(tx, user.id()));
        var organizations = OrganizationRepository.get().findByUserIdWithRoles(tx, user.id());
        c.json(200, new LoginResponse(token, refresh, expiresIn, user.toResponse(), projects, organizations));
    }

    static String passwordLoginClientId(String scope) {
        return Scopes.WRITE.equals(scope) ? "traceway-cli-write" : "traceway-cli";
    }

    /**
     * {@code authserver.IssueTokenSet}: a 15-minute scoped access JWT and a 90-day refresh token opening a new family.
     */
    public static TokenSet issueTokenSet(Handle tx, int userId, String email, String clientId, String scope) {
        return issueTokenSet(tx, userId, email, clientId, scope, UUID.randomUUID().toString());
    }

    /** {@code issueTokenSetWithFamily}: the next tokens of an existing family. */
    public static TokenSet issueTokenSet(Handle tx, int userId, String email, String clientId, String scope, String familyId) {
        String s = Scopes.WRITE.equals(scope) ? Scopes.WRITE : Scopes.READ;
        String access = Jwt.generateAccessToken(userId, email, s, clientId, ACCESS_TOKEN_TTL);
        String refresh = AuthTokens.opaque("twr_");
        RefreshTokenRepository.get().insert(tx, refresh, familyId, userId, clientId, s,
                Instant.now().plus(REFRESH_TOKEN_TTL));
        return new TokenSet(access, refresh, "Bearer", (int) ACCESS_TOKEN_TTL.toSeconds(), email, s);
    }

    public static void register(Ctx c) throws Exception {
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
        if (!config.cloudMode() && OrganizationRepository.get().hasOrganizations(tx)) {
            c.json(409, GoJson.error("You already have an Organization registered. Please use login."));
            return;
        }
        if (UserRepository.get().emailExists(tx, request.email())) {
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
        User user = UserRepository.get().create(tx, request.email(), request.name(), hashed);
        Organization org = OrganizationRepository.get().create(tx, request.organizationName(), request.timezone());
        OrganizationRepository.get().addUser(tx, org.id(), user.id(), "owner");
        AccountHooks.runPostRegistration(c, tx, org, user);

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
            project = ProjectRepository.get().createWithOrganization(tx, request.projectName(), request.framework(), org.id());
            ProjectHooks.populateDashboards(tx, project, user.id());
        }
        String token = Jwt.generateToken(user.id(), user.email());
        List<ProjectView> projects = InstanceUrl.apply(c, ProjectRepository.get().findAllViewsByUserId(tx, user.id()));
        ProjectView created = null;
        if (project != null) {
            Project p = project;
            Db.onCommit(c, () -> ProjectCache.addProject(p));
            created = InstanceUrl.apply(c, List.of(p.view(""))).getFirst();
        }
        var organizations = OrganizationRepository.get().findByUserIdWithRoles(tx, user.id());
        c.json(201, new RegisterResponse(token, user.toResponse(), created, projects, organizations));
    }

    public static void loginBundle(Ctx c) {
        Handle tx = Db.tx(c);
        int userId = AuthContext.userId(c);
        if (userId == 0) {
            c.abortWithStatus(401);
            return;
        }
        User user = UserRepository.get().findById(tx, userId).orElse(null);
        if (user == null) {
            c.abortWithStatus(401);
            return;
        }
        List<ProjectView> projects = InstanceUrl.apply(c, ProjectRepository.get().findAllViewsByUserId(tx, user.id()));
        var organizations = OrganizationRepository.get().findByUserIdWithRoles(tx, user.id());
        c.json(200, new LoginResponse("", "", 0, user.toResponse(), projects, new ArrayList<>(organizations)));
    }
}
