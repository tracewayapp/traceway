package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.auth.BearerIdentity;
import com.tracewayapp.traceway.auth.Scopes;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** {@code pat.controller.go}: personal access tokens. */
@Singleton
public final class PatController {
    static final int MAX_WRITE_PAT_DAYS = 90;

    private final PersonalAccessTokenRepository personalAccessTokenRepository;
    private final Db db;

    @Inject
    PatController(PersonalAccessTokenRepository personalAccessTokenRepository, Db db) {
        this.personalAccessTokenRepository = personalAccessTokenRepository;
        this.db = db;
    }

    public record CreatePatRequest(String name, Integer expiresInDays, String scope) {}

    public record CreatePatResponse(String id, String name, String prefix, String token, String scope, Instant createdAt,
                                    Instant expiresAt) {}

    static String parseScope(String raw) {
        return switch (raw.strip()) {
            case "", "read", Scopes.READ -> Scopes.READ;
            case "write", Scopes.WRITE -> Scopes.WRITE;
            default -> null;
        };
    }

    public void create(Ctx c) {
        int userId = AuthContext.userId(c);
        CreatePatRequest req = Bodies.bind(c, CreatePatRequest.class, "Invalid request body");
        String name = req.name().strip();
        if (name.isEmpty()) {
            throw HttpException.invalid("Name is required");
        }
        if (name.codePointCount(0, name.length()) > 100) {
            throw HttpException.invalid("Name must be 100 characters or fewer");
        }
        Integer days = req.expiresInDays();
        if (days != null && (days < 1 || days > 3650)) {
            throw HttpException.invalid("Expiry must be between 1 and 3650 days");
        }
        String scope = parseScope(req.scope());
        if (scope == null) {
            throw HttpException.invalid("Access must be read or write");
        }
        BearerIdentity identity = AuthContext.identity(c);
        if (scope.equals(Scopes.WRITE) && identity != null && identity.isAgent()) {
            throw HttpException.forbidden("The CLI, MCP clients and personal access tokens can create read tokens only. Create a write token in the dashboard under Account > Personal Access Tokens.");
        }
        if (scope.equals(Scopes.WRITE) && (days == null || days > MAX_WRITE_PAT_DAYS)) {
            throw HttpException.invalid("Write tokens must expire within 90 days");
        }
        String token = AuthTokens.newPat(scope);
        String id = UUID.randomUUID().toString();
        String prefix = token.length() <= 12 ? token : token.substring(0, 12);
        Instant expiresAt = days != null && days > 0 ? Instant.now().plus(Duration.ofDays(days)) : null;
        personalAccessTokenRepository.create(Db.tx(c), id, token, prefix, userId, name, scope, expiresAt);
        c.json(201, new CreatePatResponse(id, name, prefix, token, scope, Instant.now(), expiresAt));
    }

    public void list(Ctx c) {
        int userId = AuthContext.userId(c);
        c.json(200, db.main().withHandle(h -> personalAccessTokenRepository.listByUser(h, userId)));
    }

    public void revoke(Ctx c) {
        int rows = personalAccessTokenRepository.revoke(Db.tx(c), c.param("id"), AuthContext.userId(c));
        if (rows == 0) {
            throw HttpException.notFound("not_found");
        }
        c.json(200, GoJson.h("status", "revoked"));
    }
}
