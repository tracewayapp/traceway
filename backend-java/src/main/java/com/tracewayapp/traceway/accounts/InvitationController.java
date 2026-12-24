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
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** {@code invitation.controller.go}. */
public final class InvitationController {
    private InvitationController() {}

    static final int MAX_MEMBERS_PER_ORG = 10;
    static final Duration EXPIRY = Duration.ofDays(7);

    private static volatile Config config;

    static void init(Config cfg) {
        config = cfg;
    }

    public record InviteUserRequest(@Required @Email String email, @Required @OneOf({"admin", "user", "readonly"}) String role) {}

    public record AcceptInvitationRequest(@Required @Min(1) String name, @Required @Min(8) String password) {}

    public record InvitationInfoResponse(String email, String organizationName, String inviterName, boolean existsAsUser, String role) {}

    public static void inviteUser(Ctx c) throws Exception {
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
        if (OrganizationRepository.get().isUserMemberByEmail(tx, organizationId, request.email())) {
            c.json(409, GoJson.error("User is already a member of this organization"));
            return;
        }
        if (InvitationRepository.get().hasPendingInvitation(tx, request.email(), organizationId)) {
            c.json(409, GoJson.error("User already has a pending invitation"));
            return;
        }
        int total = OrganizationRepository.get().countMembers(tx, organizationId)
                + InvitationRepository.get().findByOrganization(tx, organizationId).size();
        if (total >= MAX_MEMBERS_PER_ORG) {
            c.json(409, GoJson.error("Organization has reached the maximum number of members"));
            return;
        }
        if (AccountHooks.memberLimit != null) {
            try {
                AccountHooks.memberLimit.check(tx, organizationId);
            } catch (ProjectHooks.LimitExceededException e) {
                c.json(422, GoJson.error(e.getMessage()));
                return;
            }
        }
        User inviter = UserRepository.get().findById(tx, userId).orElse(null);
        Organization org = OrganizationRepository.get().findById(tx, organizationId).orElse(null);
        if (inviter == null || org == null) {
            c.abortWithError(500, new IllegalStateException("Failed to get inviter or organization info"));
            return;
        }
        Invitation invitation = InvitationRepository.get().create(tx, organizationId, request.email(), request.role(), userId,
                Instant.now().plus(EXPIRY));
        Thread.ofVirtual().start(() -> sendInvitation(request.email(), inviter.name(), org.name(), invitation.token()));
        c.json(201, GoJson.h("message", "Invitation sent"));
    }

    static void sendInvitation(String to, String inviterName, String orgName, String token) {
        String url = EmailService.baseUrl() + "/accept-invitation?token=" + token;
        try {
            EmailService.send(EmailService.Email.of(List.of(to), "You've been invited to join " + orgName + " on Traceway",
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

    public static void listInvitations(Ctx c) {
        int organizationId = AuthContext.organizationId(c);
        c.json(200, Db.transaction(tx -> InvitationRepository.get().findByOrganization(tx, organizationId)));
    }

    public static void revokeInvitation(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid invitation ID"));
            return;
        }
        Invitation invitation = InvitationRepository.get().findById(tx, id).orElse(null);
        if (invitation == null) {
            c.json(404, GoJson.error("Invitation not found"));
            return;
        }
        if (invitation.organizationId() != organizationId) {
            c.json(403, GoJson.error("Access denied"));
            return;
        }
        if (!InvitationRepository.get().deletePending(tx, id)) {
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

    public static void getInvitationInfo(Ctx c) {
        String token = c.param("token");
        record Info(Invitation invitation, Organization org, User inviter, boolean exists) {}
        Info info = Db.transaction(tx -> {
            Invitation inv = InvitationRepository.get().findByToken(tx, token).orElse(null);
            if (inv == null) {
                return null;
            }
            return new Info(inv, OrganizationRepository.get().findById(tx, inv.organizationId()).orElse(null),
                    UserRepository.get().findById(tx, inv.invitedBy()).orElse(null),
                    UserRepository.get().emailExists(tx, inv.email()));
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

    public static void acceptInvitation(Ctx c) {
        Handle tx = Db.tx(c);
        String token = c.param("token");
        AcceptInvitationRequest request;
        try {
            request = c.bindJson(AcceptInvitationRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        }
        Invitation invitation = InvitationRepository.get().findByToken(tx, token).orElse(null);
        if (invitation == null) {
            c.json(404, GoJson.error("Invitation not found"));
            return;
        }
        String gone = unusable(invitation);
        if (gone != null) {
            c.json(410, GoJson.error(gone));
            return;
        }
        if (UserRepository.get().findByEmail(tx, invitation.email()).isPresent()) {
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
        User user = UserRepository.get().create(tx, invitation.email(), request.name(), hashed);
        UserRepository.get().markEmailVerified(tx, user.id(), invitation.email());
        if (!join(c, tx, invitation, user.id())) {
            return;
        }
        String jwt = Jwt.generateToken(user.id(), user.email());
        var projects = InstanceUrl.apply(c, ProjectRepository.get().findAllViewsByUserId(tx, user.id()));
        c.json(201, new LoginResponse(jwt, "", 0, user.toResponse(), projects, null));
    }

    public static void acceptExistingUser(Ctx c) {
        Handle tx = Db.tx(c);
        String token = c.param("token");
        int userId = AuthContext.userId(c);
        String email = AuthContext.userEmail(c);
        Invitation invitation = InvitationRepository.get().findByToken(tx, token).orElse(null);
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
        var projects = InstanceUrl.apply(c, ProjectRepository.get().findAllViewsByUserId(tx, userId));
        c.json(200, GoJson.h("message", "You have joined the organization", "projects", projects));
    }

    /** {@code joinInvitedOrganization}: false when it answered. */
    private static boolean join(Ctx c, Handle tx, Invitation invitation, int userId) {
        if (OrganizationRepository.get().isUserMember(tx, invitation.organizationId(), userId)) {
            c.json(409, GoJson.error("You are already a member of this organization"));
            return false;
        }
        OrganizationRepository.get().addUser(tx, invitation.organizationId(), userId, invitation.role());
        if (!InvitationRepository.get().markAccepted(tx, invitation.id())) {
            c.json(410, GoJson.error("Invitation has already been used or revoked"));
            return false;
        }
        return true;
    }

    private static boolean canCreateOrganization(Handle tx) {
        return config.cloudMode() || !OrganizationRepository.get().hasOrganizations(tx);
    }

    public static void listMine(Ctx c) {
        Handle tx = Db.tx(c);
        User user = UserRepository.get().findById(tx, AuthContext.userId(c)).orElse(null);
        if (user == null) {
            c.abortWithStatus(401);
            return;
        }
        boolean canCreate = canCreateOrganization(tx);
        List<PendingInvitation> invitations = new ArrayList<>();
        if (user.emailVerifiedAt() != null) {
            Instant now = Instant.now();
            for (PendingInvitation p : InvitationRepository.get().findPendingByEmail(tx, user.email())) {
                if (now.isBefore(p.expiresAt())) {
                    invitations.add(p);
                }
            }
        }
        c.json(200, GoJson.h("invitations", invitations, "canCreateOrganization", canCreate));
    }

    public static void acceptMine(Ctx c) {
        Handle tx = Db.tx(c);
        int userId = AuthContext.userId(c);
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid invitation ID"));
            return;
        }
        User user = UserRepository.get().findById(tx, userId).orElse(null);
        if (user == null) {
            c.abortWithStatus(401);
            return;
        }
        Invitation invitation = InvitationRepository.get().findById(tx, id).orElse(null);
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
        var projects = InstanceUrl.apply(c, ProjectRepository.get().findAllViewsByUserId(tx, userId));
        var organizations = OrganizationRepository.get().findByUserIdWithRoles(tx, userId);
        c.json(200, GoJson.h("organizationId", invitation.organizationId(), "organizations", organizations, "projects", projects));
    }
}
