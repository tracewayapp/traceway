package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.util.UrlText;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** The authorization-code exchange with a provider. */
final class OAuth2Client {
    private enum SecretIn { UNKNOWN, HEADER, BODY }

    /** A token that expires within this many seconds is as good as expired. */
    private static final long EXPIRY_DELTA_SECONDS = 10;

    private final String clientId;
    private final String clientSecret;
    private final String redirectUri;
    private final String authorizationEndpoint;
    private final String tokenEndpoint;
    private final List<String> scopes;
    private volatile SecretIn secretIn = SecretIn.UNKNOWN;

    OAuth2Client(String clientId, String clientSecret, String redirectUri, String authorizationEndpoint, String tokenEndpoint,
                 List<String> scopes) {
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.redirectUri = redirectUri;
        this.authorizationEndpoint = authorizationEndpoint;
        this.tokenEndpoint = tokenEndpoint;
        this.scopes = scopes;
    }

    String clientId() {
        return clientId;
    }

    String authorizationUrl(String state, Map<String, String> extra) {
        Map<String, String> params = new TreeMap<>(extra);
        params.put("response_type", "code");
        params.put("client_id", clientId);
        params.put("redirect_uri", redirectUri);
        params.put("scope", String.join(" ", scopes));
        params.put("state", state);
        return authorizationEndpoint + (authorizationEndpoint.contains("?") ? "&" : "?") + encode(params);
    }

    /** What the token endpoint answered. */
    record Token(String accessToken, Map<String, Object> fields) {}

    /**
     * Exchanges a code. The client secret goes in the Authorization header first and in the body when that is refused,
     * and the way that worked is used from then on.
     *
     * @param overrides parameters added to the request, replacing the defaults
     */
    Token exchange(String code, Map<String, String> overrides) throws SsoException {
        Map<String, String> params = new TreeMap<>(
                Map.of("grant_type", "authorization_code", "code", code, "redirect_uri", redirectUri));
        params.putAll(overrides);
        SecretIn known = secretIn;
        if (known != SecretIn.UNKNOWN) {
            return post(params, known);
        }
        Token token;
        SecretIn worked = SecretIn.HEADER;
        try {
            token = post(params, SecretIn.HEADER);
        } catch (SsoException e) {
            worked = SecretIn.BODY;
            token = post(params, SecretIn.BODY);
        }
        secretIn = worked;
        return token;
    }

    private Token post(Map<String, String> params, SecretIn where) throws SsoException {
        HttpRequest.Builder request = ProviderHttp.request(tokenEndpoint)
                .header("Content-Type", "application/x-www-form-urlencoded");
        Map<String, String> form = params;
        if (where == SecretIn.HEADER) {
            String credentials = UrlText.queryEscape(clientId) + ":" + UrlText.queryEscape(clientSecret);
            request.header("Authorization",
                    "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
        } else {
            form = new TreeMap<>(params);
            form.put("client_id", clientId);
            form.put("client_secret", clientSecret);
        }
        HttpResponse<byte[]> response = ProviderHttp.send(
                request.POST(HttpRequest.BodyPublishers.ofString(encode(form))).build());
        if (response.statusCode() < 200 || response.statusCode() > 299) {
            throw new SsoException("cannot fetch token: status " + response.statusCode());
        }
        return parse(response.headers().firstValue("Content-Type").orElse(""), response.body());
    }

    static Token parse(String contentType, byte[] body) throws SsoException {
        String mediaType = contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        Map<String, Object> fields = switch (mediaType) {
            case "application/x-www-form-urlencoded", "text/plain" -> {
                Map<String, Object> form = new TreeMap<>();
                UrlText.parseQuery(new String(body, StandardCharsets.UTF_8)).forEach((k, v) -> form.put(k, v.getFirst()));
                yield form;
            }
            default -> ProviderHttp.object(body);
        };
        String error = ProviderHttp.string(fields, "error");
        if (!error.isEmpty()) {
            throw new SsoException("the token endpoint answered " + error);
        }
        String accessToken = ProviderHttp.string(fields, "access_token");
        if (accessToken.isEmpty()) {
            throw new SsoException("server response missing access_token");
        }
        long expiresIn = seconds(fields.get("expires_in"));
        if (expiresIn != 0 && expiresIn <= EXPIRY_DELTA_SECONDS) {
            throw new SsoException("the token has already expired");
        }
        return new Token(accessToken, fields);
    }

    private static long seconds(Object value) {
        return switch (value) {
            case Number n -> n.longValue();
            case String s when s.matches("-?[0-9]{1,18}") -> Long.parseLong(s);
            case null, default -> 0;
        };
    }

    private static String encode(Map<String, String> params) {
        Map<String, List<String>> values = new TreeMap<>();
        params.forEach((k, v) -> values.put(k, List.of(v)));
        return UrlText.encodeQuery(values);
    }
}
