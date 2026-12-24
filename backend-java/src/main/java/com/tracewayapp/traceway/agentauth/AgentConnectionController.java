package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.RefreshTokenRepository;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Instant;

/** {@code agent_connection.controller.go}: the dashboard's setup card polls this to see a new login appear. */
@Singleton
final class AgentConnectionController {
    private final RefreshTokenRepository refreshTokenRepository;
    private final Db db;

    @Inject
    AgentConnectionController(RefreshTokenRepository refreshTokenRepository, Db db) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.db = db;
    }

    void list(Ctx c) {
        int userId = AuthContext.userId(c);
        c.json(200, db.main().withHandle(h -> refreshTokenRepository.listActiveByUser(h, userId, Instant.now())));
    }
}
