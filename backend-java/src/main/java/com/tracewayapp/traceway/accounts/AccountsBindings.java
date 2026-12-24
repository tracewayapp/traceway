package com.tracewayapp.traceway.accounts;

import dagger.Binds;

/** The repositories of accounts in the main database. */
@dagger.Module
public abstract class AccountsBindings {
    private AccountsBindings() {}

    @Binds
    abstract UserRepository userRepository(SqlUserRepository implementation);

    @Binds
    abstract OrganizationRepository organizationRepository(SqlOrganizationRepository implementation);

    @Binds
    abstract InvitationRepository invitationRepository(SqlInvitationRepository implementation);

    @Binds
    abstract ProjectUserRoleRepository projectUserRoleRepository(ProjectUserRoleRepository.Sql implementation);

    @Binds
    abstract UserPreferenceRepository userPreferenceRepository(UserPreferenceRepository.Sql implementation);

    @Binds
    abstract PersonalAccessTokenRepository personalAccessTokenRepository(PersonalAccessTokenRepository.Sql implementation);

    @Binds
    abstract AgentWriteEventRepository agentWriteEventRepository(AgentWriteEventRepository.Sql implementation);

    @Binds
    abstract RefreshTokenRepository refreshTokenRepository(RefreshTokenRepository.Sql implementation);
}
