package com.tracewayapp.traceway.services.authserver;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.dto.authserver.ApproveAuthorizationRequest;
import com.tracewayapp.traceway.dto.authserver.DenyAuthorizationRequest;
import com.tracewayapp.traceway.dto.authserver.OAuthClientResponse;
import com.tracewayapp.traceway.dto.authserver.RegisterClientRequest;
import com.tracewayapp.traceway.dto.authserver.TokenRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.TokenSet;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.models.authserver.AuthorizationCode;
import com.tracewayapp.traceway.models.authserver.OauthClient;
import com.tracewayapp.traceway.repositories.transactional.AuthorizationCodeRepository;
import com.tracewayapp.traceway.repositories.transactional.OauthClientRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.security.Scopes;
import com.tracewayapp.traceway.services.accounts.TokenIssuer;
import com.tracewayapp.traceway.util.AuthTokens;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.TextFormat;
import com.tracewayapp.traceway.util.UriReference;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Client registration (RFC 7591) and the authorization code grant with PKCE, which MCP clients sign in with. */
@Service
public class AuthorizationFlow {
    private static final Duration CODE_LIFETIME = Duration.ofMinutes(5);
    private static final int MAX_NAME_LENGTH = 100;
    private static final int MAX_REDIRECT_URIS = 10;
    private static final Pattern PKCE = Pattern.compile("[A-Za-z0-9._~-]{43,128}");

    private final OauthClientRepository oauthClientRepository;
    private final AuthorizationCodeRepository authorizationCodeRepository;
    private final UserRepository userRepository;
    private final Grantees grantees;
    private final TokenIssuer tokenIssuer;
    private final Issuer issuer;
    private final Db db;

    AuthorizationFlow(OauthClientRepository oauthClientRepository, AuthorizationCodeRepository authorizationCodeRepository,
            UserRepository userRepository, Grantees grantees, TokenIssuer tokenIssuer, Issuer issuer, Db db) {
        this.oauthClientRepository = oauthClientRepository;
        this.authorizationCodeRepository = authorizationCodeRepository;
        this.userRepository = userRepository;
        this.grantees = grantees;
        this.tokenIssuer = tokenIssuer;
        this.issuer = issuer;
        this.db = db;
    }

    /** Anybody may register a public client: it gets nothing before a user agrees on the consent page. */
    @Transactional
    public OauthClient register(RegisterClientRequest request) throws OAuthError {
        String name = Strings.trimSpace(request.clientName());
        if (name.isEmpty() || TextFormat.runeCount(name) > MAX_NAME_LENGTH) {
            throw invalidMetadata("client_name is required and must be at most 100 characters");
        }
        List<@Nullable String> redirectUris = request.redirectUris();
        if (redirectUris == null || redirectUris.isEmpty() || redirectUris.size() > MAX_REDIRECT_URIS) {
            throw invalidMetadata("redirect_uris must contain between 1 and 10 entries");
        }
        for (String uri : redirectUris) {
            String problem = RedirectUris.problem(uri == null ? "" : uri);
            if (problem != null) {
                throw invalidMetadata(problem);
            }
        }
        OauthClient client = new OauthClient(UUID.randomUUID().toString(), name, redirectUris, Instant.now());
        oauthClientRepository.create(client);
        return client;
    }

    private static OAuthError invalidMetadata(String detail) {
        return new OAuthError(OAuthError.INVALID_CLIENT_METADATA, detail);
    }

    /** The client that asks, for the user who is asked. */
    @Transactional
    public OAuthClientResponse lookup(String clientId, int userId) {
        if (clientId.isEmpty()) {
            throw ApiException.badRequest("client_id is required");
        }
        OauthClient client = oauthClientRepository.findById(clientId).orElseThrow(() -> ApiException.notFound("not_found"));
        return new OAuthClientResponse(client.name(), grantees.find(userId));
    }

    /**
     * Makes a code for the approving user, and answers where to send the browser with it.
     *
     * @param origin where the request came in
     */
    @Transactional
    public String approve(int userId, ApproveAuthorizationRequest request, String origin) throws OAuthError {
        requireRegistered(request.clientId(), request.redirectUri());
        if (!request.codeChallengeMethod().equals("S256") || !PKCE.matcher(request.codeChallenge()).matches()
                || Strings.utf8Length(request.state()) > RedirectUris.MAX_URL_BYTES) {
            throw new OAuthError(OAuthError.INVALID_REQUEST);
        }
        requireOwnResource(request.resource(), issuer.of(origin));
        Instant now = Instant.now();
        authorizationCodeRepository.pruneExpired(now);
        String code = AuthTokens.opaque("twa_");
        authorizationCodeRepository.create(code, new AuthorizationCode(request.clientId(), userId, request.redirectUri(),
                request.codeChallenge(), Scopes.parseRequested(request.scope()), now.plus(CODE_LIFETIME)));
        return RedirectUris.withAnswer(request.redirectUri(), "code", code, request.state());
    }

    /** Where to send the browser when the user refuses. */
    public String deny(DenyAuthorizationRequest request) throws OAuthError {
        requireRegistered(request.clientId(), request.redirectUri());
        return RedirectUris.withAnswer(request.redirectUri(), "error", OAuthError.ACCESS_DENIED, request.state());
    }

    private void requireRegistered(String clientId, String redirectUri) throws OAuthError {
        OauthClient client = oauthClientRepository.findById(clientId)
                .orElseThrow(() -> new OAuthError(OAuthError.INVALID_CLIENT));
        if (!RedirectUris.isRegistered(client.redirectUris(), redirectUri)) {
            throw new OAuthError(OAuthError.INVALID_REDIRECT_URI);
        }
    }

    /** What a client names as the target of its tokens (RFC 8707) has to be at the address of this server. */
    static void requireOwnResource(String resource, String issuer) throws OAuthError {
        if (resource.isEmpty()) {
            return;
        }
        UriReference wanted = Strings.utf8Length(resource) > RedirectUris.MAX_URL_BYTES ? null : UriReference.parse(resource);
        UriReference own = UriReference.parse(issuer);
        if (wanted == null || own == null || !wanted.scheme().equalsIgnoreCase(own.scheme())
                || !hostAndPort(wanted).equals(hostAndPort(own))) {
            throw new OAuthError(OAuthError.INVALID_TARGET);
        }
    }

    private static String hostAndPort(UriReference uri) {
        String host = uri.hostname().toLowerCase(Locale.ROOT);
        String implied = switch (uri.scheme()) {
            case "https" -> "443";
            case "http" -> "80";
            default -> "";
        };
        return uri.port().isEmpty() || uri.port().equals(implied) ? host : host + ":" + uri.port();
    }

    /**
     * Exchanges a code for tokens. Once found, the code is used up whether or not that succeeds, so the refusal is thrown
     * after the transaction.
     *
     * @param origin where the request came in
     */
    public TokenSet redeem(TokenRequest request, String origin) throws OAuthError {
        requireOwnResource(request.resource(), issuer.of(origin));
        if (request.clientId().isEmpty() || request.code().isEmpty() || request.codeVerifier().isEmpty()
                || request.redirectUri().isEmpty()) {
            throw new OAuthError(OAuthError.INVALID_GRANT);
        }
        TokenSet tokens = db.transaction(() -> {
            AuthorizationCode grant = authorizationCodeRepository.findByCode(request.code()).orElse(null);
            if (grant == null || authorizationCodeRepository.delete(request.code()) == 0 || !isFor(grant, request)) {
                return null;
            }
            User user = userRepository.findById(grant.userId()).orElse(null);
            return user == null ? null : tokenIssuer.issue(user, request.clientId(), grant.scope());
        });
        if (tokens == null) {
            throw new OAuthError(OAuthError.INVALID_GRANT);
        }
        return tokens;
    }

    private static boolean isFor(AuthorizationCode grant, TokenRequest request) {
        return !Instant.now().isAfter(grant.expiresAt()) && grant.clientId().equals(request.clientId())
                && grant.redirectUri().equals(request.redirectUri())
                && verifierMatches(grant.codeChallenge(), request.codeVerifier());
    }

    static boolean verifierMatches(String challenge, String verifier) {
        if (!PKCE.matcher(verifier).matches()) {
            return false;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            byte[] computed = Base64.getUrlEncoder().withoutPadding().encode(digest);
            return MessageDigest.isEqual(computed, challenge.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
