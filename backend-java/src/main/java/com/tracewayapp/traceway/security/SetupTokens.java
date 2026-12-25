package com.tracewayapp.traceway.security;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.setup.ActiveSetupToken;
import com.tracewayapp.traceway.repositories.transactional.SetupTokenRepository;
import com.tracewayapp.traceway.web.ApiRequest;
import org.springframework.stereotype.Component;

/** Finds the user and the organization a setup token was made for. */
@Component
public class SetupTokens {
    public static final String PREFIX = "tws_";

    private final SetupTokenRepository setupTokenRepository;

    SetupTokens(SetupTokenRepository setupTokenRepository) {
        this.setupTokenRepository = setupTokenRepository;
    }

    void require(ApiRequest request) {
        String token = Authentication.bearer(request);
        if (!token.startsWith(PREFIX)) {
            throw ApiException.empty(401);
        }
        ActiveSetupToken active = setupTokenRepository.findActiveByToken(token).orElseThrow(() -> ApiException.empty(401));
        request.setAttribute(Caller.USER_ID, active.userId());
        request.setAttribute(Caller.ORGANIZATION_ID, active.organizationId());
    }
}
