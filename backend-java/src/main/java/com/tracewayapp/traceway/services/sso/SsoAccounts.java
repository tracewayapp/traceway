package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.SsoSettings;
import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.models.accounts.UserOrganization;
import com.tracewayapp.traceway.repositories.transactional.InvitationRepository;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Finds or creates the account of a person whom an identity provider sent back, and applies what the provider says of them. */
@Component
class SsoAccounts {
    private final boolean cloudMode;
    private final SsoSettings.Oidc oidc;
    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;
    private final InvitationRepository invitationRepository;
    private final RoleMapping oidcRoles;

    SsoAccounts(Config config, UserRepository userRepository, OrganizationRepository organizationRepository,
            InvitationRepository invitationRepository) {
        this.cloudMode = config.cloudMode();
        this.oidc = config.sso().oidc();
        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
        this.invitationRepository = invitationRepository;
        this.oidcRoles = RoleMapping.parse(oidc.roleClaim(), oidc.roleMap());
    }

    /** @param needsSetup whether the account has no organization yet */
    record Login(User user, boolean needsSetup) {}

    /** Empty when the person needs an invitation first. */
    @Transactional
    public Optional<Login> signIn(SsoProvider provider, SsoUser person) {
        Optional<User> account = findOrCreate(provider, person);
        account.ifPresent(user -> {
            // Only an account without a password: whoever registered the address first could still know one.
            if ((user.password() == null || user.password().isEmpty()) && provider.vouchesForEmail(person)) {
                userRepository.markEmailVerified(user.id(), person.email());
            }
        });
        return account.map(user -> new Login(user, !joinOrganizations(provider, person, user)));
    }

    private Optional<User> findOrCreate(SsoProvider provider, SsoUser person) {
        Optional<User> linked = userRepository.findByOAuth(provider.name(), person.id());
        if (linked.isPresent()) {
            return linked;
        }
        Optional<User> sameAddress = userRepository.findByEmailIgnoreCase(person.email());
        if (sameAddress.isPresent()) {
            userRepository.linkOAuth(sameAddress.get().id(), provider.name(), person.id(), person.avatarUrl());
            return sameAddress;
        }
        if (!mayRegister(provider, person)) {
            return Optional.empty();
        }
        return Optional.of(userRepository.createOAuth(person.email(), person.displayName(), provider.name(), person.id(),
                person.avatarUrl()));
    }

    /**
     * An invited person who signs in instead of following the emailed link still gets an account, as long as the provider
     * vouches for the address: otherwise anyone who can type an invited address there would get in.
     */
    private boolean mayRegister(SsoProvider provider, SsoUser person) {
        return cloudMode || autoCreates(provider) || !organizationRepository.hasOrganizations()
                || (provider.vouchesForEmail(person) && isInvited(person.email()));
    }

    private boolean isInvited(String email) {
        Instant now = Instant.now();
        return invitationRepository.findPendingByEmail(email).stream()
                .anyMatch(invitation -> now.isBefore(invitation.expiresAt()));
    }

    private static boolean isOidc(SsoProvider provider) {
        return provider.name().equals("oidc");
    }

    private boolean autoCreates(SsoProvider provider) {
        return isOidc(provider) && oidc.createUsers();
    }

    /** Applies the mapped role, and joins an auto-created account to its organization; false when it still has none. */
    private boolean joinOrganizations(SsoProvider provider, SsoUser person, User user) {
        String role = isOidc(provider) && oidcRoles.enabled() ? oidcRoles.resolve(person.claims()) : "";
        List<UserOrganization> memberships = organizationRepository.findByUserIdWithRoles(user.id());
        if (!memberships.isEmpty()) {
            if (!role.isEmpty()) {
                memberships.stream().filter(membership -> !membership.role().equals("owner"))
                        .forEach(membership -> organizationRepository.updateUserRole(membership.id(), user.id(), role));
            }
            return true;
        }
        if (cloudMode || !autoCreates(provider)) {
            return false;
        }
        Optional<Organization> organization = organizationOf(person);
        organization.ifPresent(o -> organizationRepository.addUser(o.id(), user.id(), role.isEmpty() ? "user" : role));
        return organization.isPresent();
    }

    /** The organization that OIDC_ORG_CLAIM names, else the first one of the server. */
    private Optional<Organization> organizationOf(SsoUser person) {
        Optional<Organization> named = Optional.empty();
        if (!oidc.organizationClaim().isEmpty() && person.claims().get(oidc.organizationClaim()) instanceof String name
                && !name.isEmpty()) {
            named = organizationRepository.findByName(name);
        }
        return named.or(organizationRepository::findFirst);
    }
}
