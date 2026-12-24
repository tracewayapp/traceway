package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.agentauth.SetupTokenRepository.ActiveSetupToken;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/** {@code UseSetupAuth}: accepts only {@code tws_} setup tokens, which are bound to one user and organization. */
@Singleton
public final class SetupAuth {
    static final String TOKEN_PREFIX = "tws_";
    private static final String BEARER = "Bearer ";
    private static final String ORGANIZATION_ID = "setupOrganizationId";

    private final SetupTokenRepository setupTokenRepository;
    private final Db db;

    @Inject
    SetupAuth(SetupTokenRepository setupTokenRepository, Db db) {
        this.setupTokenRepository = setupTokenRepository;
        this.db = db;
    }

    public void requireSetupToken(Ctx c) throws Exception {
        String header = c.header("Authorization");
        if (!header.startsWith(BEARER + TOKEN_PREFIX)) {
            throw HttpException.empty(401);
        }
        String token = header.substring(BEARER.length());
        ActiveSetupToken active = db.main().withHandle(h -> setupTokenRepository.findActiveByToken(h, token)).orElse(null);
        if (active == null) {
            throw HttpException.empty(401);
        }
        c.set(AuthContext.USER_ID, active.userId());
        c.set(AuthContext.USER_EMAIL, active.email());
        c.set(ORGANIZATION_ID, active.organizationId());
        c.next();
    }

    /** The organization the setup token was created for. */
    static int organizationId(Ctx c) {
        Integer id = c.get(ORGANIZATION_ID);
        return id == null ? 0 : id;
    }
}
