package com.tracewayapp.traceway.agentauth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.accounts.AuthController;
import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.accounts.Models.TokenSet;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.agentauth.AuthorizationCodeRepository.AuthorizationCode;
import com.tracewayapp.traceway.agentauth.OauthClientRepository.OauthClient;
import com.tracewayapp.traceway.auth.Scopes;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.GoUri;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoQuote;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/** {@code authserver/authcode.go}: client registration (RFC 7591) and the authorization-code grant with PKCE. */
@Singleton
final class AuthorizationFlow {
    static final Duration CODE_TTL = Duration.ofMinutes(5);
    private static final int MAX_URL_BYTES = 2048;
    private static final Pattern PKCE = Pattern.compile("[A-Za-z0-9._~-]{43,128}");
    private static final Set<String> FORBIDDEN_SCHEMES = Set.of("javascript", "data", "vbscript", "file", "blob", "about");
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1");

    private final OauthClientRepository oauthClientRepository;
    private final AuthorizationCodeRepository authorizationCodeRepository;
    private final UserRepository userRepository;
    private final Db db;
    private final AuthController authController;

    @Inject
    AuthorizationFlow(OauthClientRepository oauthClientRepository, AuthorizationCodeRepository authorizationCodeRepository,
            UserRepository userRepository, Db db, AuthController authController) {
        this.oauthClientRepository = oauthClientRepository;
        this.authorizationCodeRepository = authorizationCodeRepository;
        this.userRepository = userRepository;
        this.db = db;
        this.authController = authController;
    }

    /** {@code models.AuthorizeApproveRequest}. */
    record ApproveRequest(@JsonProperty("client_id") String clientId,
                          @JsonProperty("redirect_uri") String redirectUri,
                          String state,
                          @JsonProperty("code_challenge") String codeChallenge,
                          @JsonProperty("code_challenge_method") String codeChallengeMethod,
                          String resource,
                          String scope) {}

    OauthClient register(Handle tx, String clientName, List<String> redirectUris) throws OAuthError {
        String name = GoStrings.trimSpace(clientName);
        if (name.isEmpty() || GoFormat.runeCount(name) > 100) {
            throw invalidMetadata("client_name is required and must be at most 100 characters");
        }
        if (redirectUris == null || redirectUris.isEmpty() || redirectUris.size() > 10) {
            throw invalidMetadata("redirect_uris must contain between 1 and 10 entries");
        }
        for (String uri : redirectUris) {
            String problem = redirectUriProblem(uri == null ? "" : uri);
            if (problem != null) {
                throw invalidMetadata(problem);
            }
        }
        OauthClient client = new OauthClient(UUID.randomUUID().toString(), name, redirectUris, Instant.now());
        oauthClientRepository.create(tx, client);
        return client;
    }

    private static OAuthError invalidMetadata(String detail) {
        return new OAuthError(OAuthError.INVALID_CLIENT_METADATA, detail);
    }

    /** {@code validateRedirectURI}: null when a client may register this address. */
    static String redirectUriProblem(String raw) {
        if (raw.isEmpty() || utf8Length(raw) > MAX_URL_BYTES) {
            return "redirect_uri must be a non-empty URL of at most 2048 characters";
        }
        String quoted = "redirect_uri " + GoQuote.quote(raw);
        GoUri uri = GoUri.parse(raw);
        if (uri == null) {
            return quoted + " is not a valid URL";
        }
        if (uri.scheme().isEmpty()) {
            return quoted + " must be absolute";
        }
        if (!uri.fragment().isEmpty()) {
            return quoted + " must not contain a fragment";
        }
        return switch (uri.scheme()) {
            case "https" -> uri.host().isEmpty() ? quoted + " must have a host" : null;
            case "http" -> LOOPBACK.contains(uri.hostname()) ? null : quoted + ": http is only allowed for loopback addresses";
            default -> FORBIDDEN_SCHEMES.contains(uri.scheme())
                    ? quoted + ": scheme " + GoQuote.quote(uri.scheme()) + " is not allowed" : null;
        };
    }

    /** {@code redirectURIMatches}: exact, or the same loopback host and path on any port (RFC 8252 section 7.3). */
    static boolean redirectUriMatches(List<String> registered, String presented) {
        if (registered.contains(presented)) {
            return true;
        }
        GoUri uri = loopbackHttp(presented);
        if (uri == null) {
            return false;
        }
        return registered.stream().map(AuthorizationFlow::loopbackHttp)
                .anyMatch(r -> r != null && r.hostname().equals(uri.hostname()) && r.path().equals(uri.path()));
    }

    private static GoUri loopbackHttp(String raw) {
        GoUri uri = GoUri.parse(raw);
        return uri != null && uri.scheme().equals("http") && LOOPBACK.contains(uri.hostname()) ? uri : null;
    }

    /** {@code ValidateResource}: an RFC 8707 resource must name this server's origin. */
    static void checkResource(String resource, String issuer) throws OAuthError {
        if (resource.isEmpty()) {
            return;
        }
        GoUri wanted = utf8Length(resource) > MAX_URL_BYTES ? null : GoUri.parse(resource);
        GoUri own = GoUri.parse(issuer);
        if (wanted == null || own == null || !wanted.scheme().equalsIgnoreCase(own.scheme()) || !hostAndPort(wanted).equals(hostAndPort(own))) {
            throw new OAuthError(OAuthError.INVALID_TARGET);
        }
    }

    private static String hostAndPort(GoUri uri) {
        String host = uri.hostname().toLowerCase(Locale.ROOT);
        String port = uri.port();
        boolean implied = port.isEmpty() || (uri.scheme().equals("https") && port.equals("443")) || (uri.scheme().equals("http") && port.equals("80"));
        return implied ? host : host + ":" + port;
    }

    /** Mints a code for the approving user and returns where to send the browser. */
    String approve(Handle tx, int userId, ApproveRequest req, String issuer) throws OAuthError {
        requireTarget(tx, req.clientId(), req.redirectUri());
        if (!req.codeChallengeMethod().equals("S256") || !PKCE.matcher(req.codeChallenge()).matches() || utf8Length(req.state()) > MAX_URL_BYTES) {
            throw new OAuthError(OAuthError.INVALID_REQUEST);
        }
        checkResource(req.resource(), issuer);
        AuthorizationCodeRepository codes = authorizationCodeRepository;
        codes.pruneExpired(tx, Instant.now());
        String code = AuthTokens.opaque("twa_");
        codes.create(tx, code, new AuthorizationCode(req.clientId(), userId, req.redirectUri(), req.codeChallenge(),
                Scopes.parseRequested(req.scope()), Instant.now().plus(CODE_TTL)));
        return redirect(req.redirectUri(), "code", code, req.state());
    }

    String deny(Handle h, String clientId, String redirectUri, String state) throws OAuthError {
        requireTarget(h, clientId, redirectUri);
        return redirect(redirectUri, "error", OAuthError.ACCESS_DENIED, state);
    }

    private void requireTarget(Handle h, String clientId, String redirectUri) throws OAuthError {
        OauthClient client = clientId.isEmpty() ? null : oauthClientRepository.findById(h, clientId).orElse(null);
        if (client == null) {
            throw new OAuthError(OAuthError.INVALID_CLIENT);
        }
        if (!redirectUriMatches(client.redirectUris(), redirectUri)) {
            throw new OAuthError(OAuthError.INVALID_REDIRECT_URI);
        }
    }

    static String redirect(String redirectUri, String name, String value, String state) {
        Map<String, List<String>> params = new TreeMap<>(Map.of(name, List.of(value)));
        if (!state.isEmpty()) {
            params.put("state", List.of(state));
        }
        return redirectUri + (redirectUri.contains("?") ? "&" : "?") + GoUrl.encodeQuery(params);
    }

    /** Exchanges a code for tokens. Once found, the code is spent whether or not the exchange succeeds. */
    TokenSet redeem(String clientId, String code, String verifier, String redirectUri, String resource,
            String issuer) throws OAuthError {
        checkResource(resource, issuer);
        if (clientId.isEmpty() || code.isEmpty() || verifier.isEmpty() || redirectUri.isEmpty()) {
            throw new OAuthError(OAuthError.INVALID_GRANT);
        }
        TokenSet tokens = db.transaction(tx -> {
            AuthorizationCodeRepository codes = authorizationCodeRepository;
            AuthorizationCode grant = codes.findByCode(tx, code).orElse(null);
            if (grant == null || codes.delete(tx, code) == 0) {
                return null;
            }
            if (Instant.now().isAfter(grant.expiresAt()) || !grant.clientId().equals(clientId)
                    || !grant.redirectUri().equals(redirectUri) || !verifierMatches(grant.codeChallenge(), verifier)) {
                return null;
            }
            User user = userRepository.findById(tx, grant.userId()).orElse(null);
            return user == null ? null : authController.issueTokenSet(tx, user.id(), user.email(), clientId, grant.scope());
        });
        if (tokens == null) {
            throw new OAuthError(OAuthError.INVALID_GRANT);
        }
        return tokens;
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

    private static int utf8Length(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }
}
