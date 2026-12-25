package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.dto.accounts.AcceptInvitationRequest;
import com.tracewayapp.traceway.dto.accounts.InvitationInfoResponse;
import com.tracewayapp.traceway.dto.accounts.JoinedOrganizationResponse;
import com.tracewayapp.traceway.dto.accounts.LoginResponse;
import com.tracewayapp.traceway.dto.accounts.MyInvitationsResponse;
import com.tracewayapp.traceway.dto.accounts.PendingInvitationResponse;
import com.tracewayapp.traceway.dto.accounts.UserOrganizationResponse;
import com.tracewayapp.traceway.dto.accounts.UserResponse;
import com.tracewayapp.traceway.dto.projects.ProjectResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.Invitation;
import com.tracewayapp.traceway.models.accounts.PendingInvitation;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.models.projects.UserProject;
import com.tracewayapp.traceway.repositories.transactional.InvitationRepository;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.security.Jwt;
import com.tracewayapp.traceway.security.Passwords;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Joining an organization by invitation: with the emailed link, which makes an account or belongs to one, or from the
 * dashboard, where an account whose address is proven sees what was sent to it.
 */
@Service
public class JoinService {
    private static final String NOT_FOUND = "Invitation not found";

    private final Config config;
    private final Db db;
    private final InvitationRepository invitationRepository;
    private final OrganizationRepository organizationRepository;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;
    private final Jwt jwt;

    JoinService(Config config, Db db, InvitationRepository invitationRepository, OrganizationRepository organizationRepository,
            UserRepository userRepository, ProjectRepository projectRepository, Jwt jwt) {
        this.config = config;
        this.db = db;
        this.invitationRepository = invitationRepository;
        this.organizationRepository = organizationRepository;
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
        this.jwt = jwt;
    }

    @Transactional
    public InvitationInfoResponse info(String token) {
        Invitation invitation = usable(token);
        return new InvitationInfoResponse(invitation.email(),
                organizationRepository.findById(invitation.organizationId()).orElseThrow().name(),
                userRepository.findById(invitation.invitedBy()).orElseThrow().name(),
                userRepository.findByEmail(invitation.email()).isPresent(), invitation.role());
    }

    /** Makes an account for the invited address, which the link proves, and signs it in. */
    public LoginResponse register(String token, AcceptInvitationRequest request, String backendUrl) {
        requireNoAccount(usable(token));
        String password = Passwords.hash(request.password());
        return db.transaction(() -> {
            // The invitation may have been used or revoked while the password was hashed.
            Invitation invitation = usable(token);
            requireNoAccount(invitation);
            User user = userRepository.create(invitation.email(), request.name(), password);
            userRepository.markEmailVerified(user.id(), invitation.email());
            join(invitation, user.id());
            return new LoginResponse(jwt.generateToken(user.id(), user.email()), "", 0, UserResponse.of(user),
                    ProjectResponse.listOf(projectsOf(user.id()), backendUrl), null);
        });
    }

    private void requireNoAccount(Invitation invitation) {
        if (userRepository.findByEmail(invitation.email()).isPresent()) {
            throw ApiException.conflict("User already exists. Please log in and accept the invitation.");
        }
    }

    /** Joins with the account that is signed in, and answers all its projects. */
    @Transactional
    public List<UserProject> accept(String token, BearerIdentity caller) {
        Invitation invitation = usable(token);
        if (!caller.email().equals(invitation.email())) {
            throw ApiException.forbidden("This invitation was sent to a different email address. Please log in before trying to"
                    + " Accept the invitation.");
        }
        join(invitation, caller.userId());
        return projectsOf(caller.userId());
    }

    /** The invitations sent to the address of an account, and none while nothing proves that the address is theirs. */
    @Transactional
    public MyInvitationsResponse mine(int userId) {
        User user = account(userId);
        Instant now = Instant.now();
        List<PendingInvitation> invitations = user.emailVerifiedAt() == null ? List.of()
                : invitationRepository.findPendingByEmail(user.email()).stream()
                        .filter(invitation -> now.isBefore(invitation.expiresAt())).toList();
        boolean canCreateOrganization = config.cloudMode() || !organizationRepository.hasOrganizations();
        return new MyInvitationsResponse(canCreateOrganization, invitations.stream().map(PendingInvitationResponse::of).toList());
    }

    /** Joins with one of those. */
    @Transactional
    public JoinedOrganizationResponse acceptMine(int userId, int id, String backendUrl) {
        User user = account(userId);
        Invitation invitation = invitationRepository.findById(id)
                .filter(found -> user.emailVerifiedAt() != null && found.email().equalsIgnoreCase(user.email()))
                .orElseThrow(() -> ApiException.notFound(NOT_FOUND));
        requireUsable(invitation);
        join(invitation, userId);
        return new JoinedOrganizationResponse(invitation.organizationId(),
                UserOrganizationResponse.listOf(organizationRepository.findByUserIdWithRoles(userId)),
                ProjectResponse.listOf(projectsOf(userId), backendUrl));
    }

    private User account(int userId) {
        return userRepository.findById(userId).orElseThrow(() -> ApiException.empty(401));
    }

    private List<UserProject> projectsOf(int userId) {
        return projectRepository.findByUserIdWithRoles(userId);
    }

    private Invitation usable(String token) {
        Invitation invitation = invitationRepository.findByToken(token).orElseThrow(() -> ApiException.notFound(NOT_FOUND));
        requireUsable(invitation);
        return invitation;
    }

    private static void requireUsable(Invitation invitation) {
        if (!invitation.status().equals("pending")) {
            throw gone("Invitation has already been used or expired");
        }
        if (Instant.now().isAfter(invitation.expiresAt())) {
            throw gone("Invitation has expired");
        }
    }

    private void join(Invitation invitation, int userId) {
        if (organizationRepository.isUserMember(invitation.organizationId(), userId)) {
            throw ApiException.conflict("You are already a member of this organization");
        }
        organizationRepository.addUser(invitation.organizationId(), userId, invitation.role());
        if (!invitationRepository.markAccepted(invitation.id())) {
            throw gone("Invitation has already been used or revoked");
        }
    }

    private static ApiException gone(String message) {
        return new ApiException(410, message);
    }
}
