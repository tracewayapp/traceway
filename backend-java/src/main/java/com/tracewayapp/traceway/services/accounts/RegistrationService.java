package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.dto.accounts.RegisterRequest;
import com.tracewayapp.traceway.dto.accounts.RegisterResponse;
import com.tracewayapp.traceway.dto.accounts.UserOrganizationResponse;
import com.tracewayapp.traceway.dto.accounts.UserResponse;
import com.tracewayapp.traceway.dto.projects.ProjectResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.NewOrganization;
import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.security.Jwt;
import com.tracewayapp.traceway.security.Passwords;
import com.tracewayapp.traceway.services.projects.ProjectCreation;
import com.tracewayapp.traceway.services.projects.ProjectValidation;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** New accounts with an organization of their own. Whoever is invited to one joins through {@link JoinService}. */
@Service
public class RegistrationService {
    private final Config config;
    private final Db db;
    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;
    private final OrganizationCreation organizationCreation;
    private final ProjectCreation projectCreation;
    private final Turnstile turnstile;
    private final Jwt jwt;

    RegistrationService(Config config, Db db, UserRepository userRepository, OrganizationRepository organizationRepository,
            ProjectRepository projectRepository, OrganizationCreation organizationCreation, ProjectCreation projectCreation,
            Turnstile turnstile, Jwt jwt) {
        this.config = config;
        this.db = db;
        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
        this.projectRepository = projectRepository;
        this.organizationCreation = organizationCreation;
        this.projectCreation = projectCreation;
        this.turnstile = turnstile;
        this.jwt = jwt;
    }

    public RegisterResponse register(RegisterRequest request, String clientAddress, String backendUrl) {
        turnstile.requireHuman(request.captchaToken(), clientAddress);
        requireFree(request.email());
        String password = Passwords.hash(request.password());
        return db.transaction(() -> {
            // Somebody else may have registered while the password was hashed.
            requireFree(request.email());
            User user = userRepository.create(request.email(), request.name(), password);
            return setUp(user, request.organization(), backendUrl);
        });
    }

    private void requireFree(String email) {
        if (!config.cloudMode() && organizationRepository.hasOrganizations()) {
            throw ApiException.conflict("You already have an Organization registered. Please use login.");
        }
        if (userRepository.findByEmail(email).isPresent()) {
            throw ApiException.conflict("Email already exists");
        }
    }

    /** Makes the organization of an account that has none, with its first project if one is named, and signs the account in. */
    @Transactional
    public RegisterResponse setUp(User user, NewOrganization named, String backendUrl) {
        checkProject(named);
        Organization organization = organizationCreation.create(named.name(), named.timezone(), user);
        ProjectResponse project = null;
        if (named.hasProject()) {
            project = ProjectResponse.of(
                    projectCreation.create(named.projectName(), named.framework(), organization.id(), user.id()), "", backendUrl);
        }
        return new RegisterResponse(jwt.generateToken(user.id(), user.email()), UserResponse.of(user), project,
                ProjectResponse.listOf(projectRepository.findByUserIdWithRoles(user.id()), backendUrl),
                UserOrganizationResponse.listOf(organizationRepository.findByUserIdWithRoles(user.id())));
    }

    /** Refuses a first project that lacks its name or its framework. */
    public static void checkProject(NewOrganization named) {
        if (!named.hasProject()) {
            return;
        }
        if (named.projectName().isEmpty() || named.framework().isEmpty()) {
            throw ApiException.badRequest("projectName and framework must be provided together");
        }
        if (!ProjectValidation.VALID_FRAMEWORKS.contains(named.framework())) {
            ProjectValidation.reportUnknown(named.framework(), "Invalid framework received during registration");
            throw ApiException.badRequest(ProjectValidation.INVALID_FRAMEWORK);
        }
    }
}
