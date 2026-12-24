package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.agentauth.sso.OAuthSessionRepository;
import dagger.Binds;

/** The repositories of agentauth in the main database. */
@dagger.Module
public abstract class AgentAuthBindings {
    private AgentAuthBindings() {}

    @Binds
    abstract DeviceAuthorizationRepository deviceAuthorizationRepository(DeviceAuthorizationRepository.Sql implementation);

    @Binds
    abstract AuthorizationCodeRepository authorizationCodeRepository(AuthorizationCodeRepository.Sql implementation);

    @Binds
    abstract OauthClientRepository oauthClientRepository(OauthClientRepository.Sql implementation);

    @Binds
    abstract OAuthSessionRepository oAuthSessionRepository(OAuthSessionRepository.Sql implementation);

    @Binds
    abstract SetupTokenRepository setupTokenRepository(SetupTokenRepository.Sql implementation);

    @Binds
    abstract SetupPlanRepository setupPlanRepository(SetupPlanRepository.Sql implementation);
}
