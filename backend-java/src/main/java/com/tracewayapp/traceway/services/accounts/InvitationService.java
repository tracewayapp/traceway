package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.dto.accounts.InviteRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.Invitation;
import com.tracewayapp.traceway.models.accounts.InvitationWithInviter;
import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.repositories.transactional.InvitationRepository;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The invitations of an organization, as its administrators see them. {@link JoinService} is the side of the invited. */
@Service
public class InvitationService {
    private static final int MAX_MEMBERS = 10;
    private static final Duration LIFETIME = Duration.ofDays(7);

    private final InvitationRepository invitationRepository;
    private final OrganizationRepository organizationRepository;
    private final UserRepository userRepository;
    private final PlanLimits planLimits;
    private final AccountEmails accountEmails;

    InvitationService(InvitationRepository invitationRepository, OrganizationRepository organizationRepository,
            UserRepository userRepository, PlanLimits planLimits, AccountEmails accountEmails) {
        this.invitationRepository = invitationRepository;
        this.organizationRepository = organizationRepository;
        this.userRepository = userRepository;
        this.planLimits = planLimits;
        this.accountEmails = accountEmails;
    }

    public List<InvitationWithInviter> list(int organizationId) {
        return invitationRepository.findPendingByOrganization(organizationId);
    }

    @Transactional
    public void invite(int organizationId, int inviterId, InviteRequest request) {
        if (organizationRepository.isUserMemberByEmail(organizationId, request.email())) {
            throw ApiException.conflict("User is already a member of this organization");
        }
        if (invitationRepository.hasPendingInvitation(request.email(), organizationId)) {
            throw ApiException.conflict("User already has a pending invitation");
        }
        if (organizationRepository.countMembers(organizationId) + list(organizationId).size() >= MAX_MEMBERS) {
            throw ApiException.conflict("Organization has reached the maximum number of members");
        }
        planLimits.checkMembers(organizationId);
        User inviter = userRepository.findById(inviterId).orElseThrow();
        Organization organization = organizationRepository.findById(organizationId).orElseThrow();
        Invitation invitation = invitationRepository.create(organizationId, request.email(), request.role(), inviterId,
                Instant.now().plus(LIFETIME));
        accountEmails.sendInvitation(invitation, inviter.name(), organization.name());
    }

    @Transactional
    public void revoke(int organizationId, int id) {
        Invitation invitation = invitationRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("Invitation not found"));
        if (invitation.organizationId() != organizationId) {
            throw ApiException.forbidden("Access denied");
        }
        if (!invitationRepository.deletePending(id)) {
            throw ApiException.conflict("The invitation has already been accepted. Remove the member instead.");
        }
    }
}
