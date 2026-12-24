package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.Invitation;
import com.tracewayapp.traceway.accounts.Models.LoginResponse;
import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.Models.PendingInvitation;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.auth.Jwt;
import com.tracewayapp.traceway.auth.Passwords;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.email.EmailService;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.http.binding.Email;
import com.tracewayapp.traceway.http.binding.Min;
import com.tracewayapp.traceway.http.binding.OneOf;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.InstanceUrl;
import com.tracewayapp.traceway.projects.ProjectHooks;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoFormat;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** {@code invitation.controller.go}. */
@Singleton
public final class InvitationController {
    static final int MAX_MEMBERS_PER_ORG = 10;
    static final Duration EXPIRY = Duration.ofDays(7);



    private final OrganizationRepository organizationRepository;
    private final InvitationRepository invitationRepository;
    private final AccountHooks accountHooks;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;
    private final Config config;
    private final EmailService emailService;
    private final Db db;
    private final InstanceUrl instanceUrl;
    private final Jwt jwt;

    @Inject
    InvitationController(OrganizationRepository organizationRepository, InvitationRepository invitationRepository,
            AccountHooks accountHooks, UserRepository userRepository, ProjectRepository projectRepository, Config config,
            EmailService emailService, Db db, InstanceUrl instanceUrl, Jwt jwt) {
        this.organizationRepository = organizationRepository;
        this.invitationRepository = invitationRepository;
        this.accountHooks = accountHooks;
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
        this.config = config;
        this.emailService = emailService;
        this.db = db;
        this.instanceUrl = instanceUrl;
        this.jwt = jwt;
    }

    public record InviteUserRequest(@Required @Email String email, @Required @OneOf({"admin", "user", "readonly"}) String role) {}

    public record AcceptInvitationRequest(@Required @Min(1) String name, @Required @Min(8) String password) {}

    public record InvitationInfoResponse(String email, String organizationName, String inviterName, boolean existsAsUser, String role) {}

    public void inviteUser(Ctx c) throws Exception {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        int userId = AuthContext.userId(c);
        InviteUserRequest request;
        try {
            request = c.bindJson(InviteUserRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        }
        if (organizationRepository.isUserMemberByEmail(tx, organizationId, request.email())) {
            c.json(409, GoJson.error("User is already a member of this organization"));
            return;
        }
        if (invitationRepository.hasPendingInvitation(tx, request.email(), organizationId)) {
            c.json(409, GoJson.error("User already has a pending invitation"));
            return;
        }
        int total = organizationRepository.countMembers(tx, organizationId)
                + invitationRepository.findByOrganization(tx, organizationId).size();
        if (total >= MAX_MEMBERS_PER_ORG) {
            c.json(409, GoJson.error("Organization has reached the maximum number of members"));
            return;
        }
        if (accountHooks.memberLimit != null) {
            try {
                accountHooks.memberLimit.check(tx, organizationId);
            } catch (ProjectHooks.LimitExceededException e) {
                c.json(422, GoJson.error(e.getMessage()));
                return;
            }
        }
        User inviter = userRepository.findById(tx, userId).orElse(null);
        Organization org = organizationRepository.findById(tx, organizationId).orElse(null);
        if (inviter == null || org == null) {
            c.abortWithError(500, new IllegalStateException("Failed to get inviter or organization info"));
            return;
        }
        Invitation invitation = invitationRepository.create(tx, organizationId, request.email(), request.role(), userId,
                Instant.now().plus(EXPIRY));
        Thread.ofVirtual().start(() -> sendInvitation(request.email(), inviter.name(), org.name(), invitation.token()));
        c.json(201, GoJson.h("message", "Invitation sent"));
    }

    void sendInvitation(String to, String inviterName, String orgName, String token) {
        String url = emailService.baseUrl() + "/accept-invitation?token=" + token;
        try {
            emailService.send(EmailService.Email.of(List.of(to), "You've been invited to join " + orgName + " on Traceway",
                    """
                            Hello,

                            %s has invited you to join %s on Traceway.

                            Click the link below to accept the invitation:
                            %s

                            This invitation will expire in 7 days.

                            If you did not expect this invitation, you can safely ignore this email.

                            Best regards,
                            The Traceway Team
                            """.formatted(inviterName, orgName, url),
                    "invitation", new InvitationData(inviterName, orgName), "Join " + orgName + " on Traceway", url,
                    "This invitation expires in 7 days. If you did not expect it, you can safely ignore this email."));
            Log.logf("Invitation email sent to %s for organization %s", to, orgName);
        } catch (Exception e) {
            Log.logf("Failed to send invitation email to %s: %s", to, e.getMessage());
        }
    }

    /** {@code invitationData}. */
    public record InvitationData(String inviterName, String orgName) {}

    public void listInvitations(Ctx c) {
        int organizationId = AuthContext.organizationId(c);
        c.json(200, db.transaction(tx -> invitationRepository.findByOrganization(tx, organizationId)));
    }

    public void revokeInvitation(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid invitation ID"));
            return;
        }
        Invitation invitation = invitationRepository.findById(tx, id).orElse(null);
        if (invitation == null) {
            c.json(404, GoJson.error("Invitation not found"));
            return;
        }
        if (invitation.organizationId() != organizationId) {
            c.json(403, GoJson.error("Access denied"));
            return;
        }
        if (!invitationRepository.deletePending(tx, id)) {
            c.json(409, GoJson.error("The invitation has already been accepted. Remove the member instead."));
            return;
        }
        c.json(200, GoJson.h("message", "Invitation revoked"));
    }

    /** Null when usable, else the 410 message. */
    private static String unusable(Invitation invitation) {
        if (!invitation.status().equals("pending")) {
            return "Invitation has already been used or expired";
        }
        if (Instant.now().isAfter(invitation.expiresAt())) {
            return "Invitation has expired";
        }
        return null;
    }

    public void getInvitationInfo(Ctx c) {
        String token = c.param("token");
        record Info(Invitation invitation, Organization org, User inviter, boolean exists) {}
        Info info = db.transaction(tx -> {
            Invitation inv = invitationRepository.findByToken(tx, token).orElse(null);
            if (inv == null) {
                return null;
            }
            return new Info(inv, organizationRepository.findById(tx, inv.organizationId()).orElse(null),
                    userRepository.findById(tx, inv.invitedBy()).orElse(null),
                    userRepository.emailExists(tx, inv.email()));
        });
        if (info == null) {
            c.json(404, GoJson.error("Invitation not found"));
            return;
        }
        String gone = unusable(info.invitation());
        if (gone != null) {
            c.json(410, GoJson.error(gone));
            return;
        }
        c.json(200, new InvitationInfoResponse(info.invitation().email(), info.org().name(), info.inviter().name(),
                info.exists(), info.invitation().role()));
    }

    public void acceptInvitation(Ctx c) {
        Handle tx = Db.tx(c);
        String token = c.param("token");
        AcceptInvitationRequest request;
        try {
            request = c.bindJson(AcceptInvitationRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        }
        Invitation invitation = invitationRepository.findByToken(tx, token).orElse(null);
        if (invitation == null) {
            c.json(404, GoJson.error("Invitation not found"));
            return;
        }
        String gone = unusable(invitation);
        if (gone != null) {
            c.json(410, GoJson.error(gone));
            return;
        }
        if (userRepository.findByEmail(tx, invitation.email()).isPresent()) {
            c.json(409, GoJson.error("User already exists. Please log in and accept the invitation."));
            return;
        }
        String hashed;
        try {
            hashed = Passwords.hash(request.password());
        } catch (IllegalArgumentException e) {
            c.abortWithError(500, e);
            return;
        }
        User user = userRepository.create(tx, invitation.email(), request.name(), hashed);
        userRepository.markEmailVerified(tx, user.id(), invitation.email());
        if (!join(c, tx, invitation, user.id())) {
            return;
        }
        String jwt = this.jwt.generateToken(user.id(), user.email());
        var projects = instanceUrl.apply(c, projectRepository.findAllViewsByUserId(tx, user.id()));
        c.json(201, new LoginResponse(jwt, "", 0, user.toResponse(), projects, null));
    }

    public void acceptExistingUser(Ctx c) {
        Handle tx = Db.tx(c);
        String token = c.param("token");
        int userId = AuthContext.userId(c);
        String email = AuthContext.userEmail(c);
        Invitation invitation = invitationRepository.findByToken(tx, token).orElse(null);
        if (invitation == null) {
            c.json(404, GoJson.error("Invitation not found"));
            return;
        }
        String gone = unusable(invitation);
        if (gone != null) {
            c.json(410, GoJson.error(gone));
            return;
        }
        if (!email.equals(invitation.email())) {
            c.json(403, GoJson.error("This invitation was sent to a different email address. Please log in before trying to Accept the invitation."));
            return;
        }
        if (!join(c, tx, invitation, userId)) {
            return;
        }
        var projects = instanceUrl.apply(c, projectRepository.findAllViewsByUserId(tx, userId));
        c.json(200, GoJson.h("message", "You have joined the organization", "projects", projects));
    }

    /** {@code joinInvitedOrganization}: false when it answered. */
    private boolean join(Ctx c, Handle tx, Invitation invitation, int userId) {
        if (organizationRepository.isUserMember(tx, invitation.organizationId(), userId)) {
            c.json(409, GoJson.error("You are already a member of this organization"));
            return false;
        }
        organizationRepository.addUser(tx, invitation.organizationId(), userId, invitation.role());
        if (!invitationRepository.markAccepted(tx, invitation.id())) {
            c.json(410, GoJson.error("Invitation has already been used or revoked"));
            return false;
        }
        return true;
    }

    private boolean canCreateOrganization(Handle tx) {
        return config.cloudMode() || !organizationRepository.hasOrganizations(tx);
    }

    public void listMine(Ctx c) {
        Handle tx = Db.tx(c);
        User user = userRepository.findById(tx, AuthContext.userId(c)).orElse(null);
        if (user == null) {
            c.abortWithStatus(401);
            return;
        }
        boolean canCreate = canCreateOrganization(tx);
        List<PendingInvitation> invitations = new ArrayList<>();
        if (user.emailVerifiedAt() != null) {
            Instant now = Instant.now();
            for (PendingInvitation p : invitationRepository.findPendingByEmail(tx, user.email())) {
                if (now.isBefore(p.expiresAt())) {
                    invitations.add(p);
                }
            }
        }
        c.json(200, GoJson.h("invitations", invitations, "canCreateOrganization", canCreate));
    }

    public void acceptMine(Ctx c) {
        Handle tx = Db.tx(c);
        int userId = AuthContext.userId(c);
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid invitation ID"));
            return;
        }
        User user = userRepository.findById(tx, userId).orElse(null);
        if (user == null) {
            c.abortWithStatus(401);
            return;
        }
        Invitation invitation = invitationRepository.findById(tx, id).orElse(null);
        if (invitation == null || !invitation.email().equalsIgnoreCase(user.email()) || user.emailVerifiedAt() == null) {
            c.json(404, GoJson.error("Invitation not found"));
            return;
        }
        String gone = unusable(invitation);
        if (gone != null) {
            c.json(410, GoJson.error(gone));
            return;
        }
        if (!join(c, tx, invitation, userId)) {
            return;
        }
        var projects = instanceUrl.apply(c, projectRepository.findAllViewsByUserId(tx, userId));
        var organizations = organizationRepository.findByUserIdWithRoles(tx, userId);
        c.json(200, GoJson.h("organizationId", invitation.organizationId(), "organizations", organizations, "projects", projects));
    }
}
