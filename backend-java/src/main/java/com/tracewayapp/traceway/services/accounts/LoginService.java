package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.dto.accounts.LoginRequest;
import com.tracewayapp.traceway.dto.accounts.LoginResponse;
import com.tracewayapp.traceway.dto.accounts.UserOrganizationResponse;
import com.tracewayapp.traceway.dto.accounts.UserResponse;
import com.tracewayapp.traceway.dto.projects.ProjectResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.TokenSet;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.security.Jwt;
import com.tracewayapp.traceway.security.Passwords;
import com.tracewayapp.traceway.security.Scopes;
import org.springframework.stereotype.Service;

/** Signing in with a password, and what the dashboard and the CLI are told about whoever signed in. */
@Service
public class LoginService {
    private static final String CLI = "traceway-cli";
    private static final String WRITE_CLI = "traceway-cli-write";

    private final Config config;
    private final Db db;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;
    private final OrganizationRepository organizationRepository;
    private final TokenIssuer tokenIssuer;
    private final Jwt jwt;

    LoginService(Config config, Db db, UserRepository userRepository, ProjectRepository projectRepository,
            OrganizationRepository organizationRepository, TokenIssuer tokenIssuer, Jwt jwt) {
        this.config = config;
        this.db = db;
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
        this.organizationRepository = organizationRepository;
        this.tokenIssuer = tokenIssuer;
        this.jwt = jwt;
    }

    /** Refuses on a server where people only sign in through a provider. */
    public void requirePasswordLogin() {
        if (!config.security().passwordLogin()) {
            throw ApiException.forbidden("Password login is disabled. Please use SSO to sign in.");
        }
    }

    /** The same for an unknown address and a wrong password, so that nobody can ask which addresses have an account. */
    public static ApiException unknownCredentials() {
        return new ApiException(401, "Invalid email or password");
    }

    public LoginResponse login(LoginRequest request, String backendUrl) {
        User user = userRepository.findByEmail(request.email())
                .filter(found -> Passwords.check(request.password(), found.password()))
                .orElseThrow(LoginService::unknownCredentials);
        return db.transaction(() -> switch (request.scope()) {
            case "" -> response(user, jwt.generateToken(user.id(), user.email()), "", 0, backendUrl);
            case Scopes.READ -> response(user, tokenIssuer.issue(user, CLI, Scopes.READ), backendUrl);
            case Scopes.WRITE -> response(user, tokenIssuer.issue(user, WRITE_CLI, Scopes.WRITE), backendUrl);
            default -> throw ApiException.badRequest("Unknown scope");
        });
    }

    /** The same for somebody who is signed in already, and so without a token. */
    public LoginResponse current(int userId, String backendUrl) {
        User user = userRepository.findById(userId).orElseThrow(() -> ApiException.empty(401));
        return response(user, "", "", 0, backendUrl);
    }

    private LoginResponse response(User user, TokenSet tokens, String backendUrl) {
        return response(user, tokens.accessToken(), tokens.refreshToken(), tokens.expiresIn(), backendUrl);
    }

    private LoginResponse response(User user, String token, String refreshToken, int expiresIn, String backendUrl) {
        return new LoginResponse(token, refreshToken, expiresIn, UserResponse.of(user),
                ProjectResponse.listOf(projectRepository.findByUserIdWithRoles(user.id()), backendUrl),
                UserOrganizationResponse.listOf(organizationRepository.findByUserIdWithRoles(user.id())));
    }
}
