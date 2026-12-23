package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.RefreshTokenRepository;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;

import java.time.Instant;

/** {@code agent_connection.controller.go}: the dashboard's setup card polls this to see a new login appear. */
final class AgentConnectionController {
    private AgentConnectionController() {}

    static void list(Ctx c) {
        int userId = AuthContext.userId(c);
        c.json(200, Db.main().withHandle(h -> RefreshTokenRepository.get().listActiveByUser(h, userId, Instant.now())));
    }
}
