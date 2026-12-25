package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.dto.accounts.CreateTokenRequest;
import com.tracewayapp.traceway.dto.accounts.CreatedTokenResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.PersonalAccessToken;
import com.tracewayapp.traceway.repositories.transactional.PersonalAccessTokenRepository;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.security.Scopes;
import com.tracewayapp.traceway.util.AuthTokens;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.TextFormat;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The tokens people make for the CLI, scripts and agents. */
@Service
public class PersonalAccessTokenService {
    private static final int MAX_NAME_LENGTH = 100;
    private static final int MAX_DAYS = 3650;
    private static final int MAX_WRITE_DAYS = 90;
    private static final String READ_TOKEN = "twp_";
    private static final String WRITE_TOKEN = "tww_";
    /** How much of a token its list shows. */
    private static final int PREFIX_LENGTH = 12;

    private final PersonalAccessTokenRepository personalAccessTokenRepository;

    PersonalAccessTokenService(PersonalAccessTokenRepository personalAccessTokenRepository) {
        this.personalAccessTokenRepository = personalAccessTokenRepository;
    }

    public List<PersonalAccessToken> list(int userId) {
        return personalAccessTokenRepository.listByUser(userId);
    }

    @Transactional
    public CreatedTokenResponse create(BearerIdentity caller, CreateTokenRequest request) {
        String name = Strings.trimSpace(request.name());
        Integer days = request.expiresInDays();
        requireName(name);
        if (days != null && (days < 1 || days > MAX_DAYS)) {
            throw ApiException.invalid("Expiry must be between 1 and 3650 days");
        }
        String scope = scope(request.scope());
        if (scope.equals(Scopes.WRITE)) {
            requireWriteToken(caller, days);
        }
        String token = AuthTokens.opaque(scope.equals(Scopes.WRITE) ? WRITE_TOKEN : READ_TOKEN);
        Instant now = Instant.now();
        PersonalAccessToken described = new PersonalAccessToken(UUID.randomUUID().toString(), token.substring(0, PREFIX_LENGTH),
                name, scope, null, days == null ? null : now.plus(Duration.ofDays(days)), now);
        personalAccessTokenRepository.create(caller.userId(), token, described);
        return CreatedTokenResponse.of(token, described);
    }

    private static void requireName(String name) {
        if (name.isEmpty()) {
            throw ApiException.invalid("Name is required");
        }
        if (TextFormat.runeCount(name) > MAX_NAME_LENGTH) {
            throw ApiException.invalid("Name must be 100 characters or fewer");
        }
    }

    private static String scope(String access) {
        return switch (Strings.trimSpace(access)) {
            case "", "read", Scopes.READ -> Scopes.READ;
            case "write", Scopes.WRITE -> Scopes.WRITE;
            default -> throw ApiException.invalid("Access must be read or write");
        };
    }

    /** An agent never makes one, so that its own write access ends when its token does. */
    private static void requireWriteToken(BearerIdentity caller, @Nullable Integer days) {
        if (caller.isAgent()) {
            throw ApiException.forbidden("The CLI, MCP clients and personal access tokens can create read tokens only."
                    + " Create a write token in the dashboard under Account > Personal Access Tokens.");
        }
        if (days == null || days > MAX_WRITE_DAYS) {
            throw ApiException.invalid("Write tokens must expire within 90 days");
        }
    }

    @Transactional
    public void revoke(int userId, String id) {
        if (!personalAccessTokenRepository.revoke(id, userId)) {
            throw ApiException.notFound("not_found");
        }
    }
}
