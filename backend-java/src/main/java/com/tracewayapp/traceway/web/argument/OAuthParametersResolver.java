package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.dto.authserver.TokenRequest;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.services.authserver.OAuthError;
import com.tracewayapp.traceway.util.UrlText;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.error.ApiExceptionHandler;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import tools.jackson.core.JacksonException;

/** Resolves the {@link OAuthParameters} parameters. */
@Component
public class OAuthParametersResolver implements HandlerMethodArgumentResolver {
    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(OAuthParameters.class);
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest request,
            WebDataBinderFactory binders) throws OAuthError {
        Optional<TokenRequest> parameters;
        try {
            parameters = read(ApiRequest.of(request.getNativeRequest(HttpServletRequest.class)));
        } catch (IOException e) {
            throw ApiExceptionHandler.refusal(e);
        }
        if (parameters.isEmpty() && parameter.getParameterAnnotation(OAuthParameters.class).required()) {
            throw new OAuthError(OAuthError.INVALID_REQUEST);
        }
        return parameters.orElse(TokenRequest.EMPTY);
    }

    /** Empty when what the client sent is neither JSON nor a form, whichever it says it is. */
    public static Optional<TokenRequest> read(ApiRequest request) throws IOException {
        byte[] body = request.body().buffer();
        String contentType = request.header("Content-Type").split(";", 2)[0].trim();
        if (contentType.equals("application/json")) {
            try {
                return Optional.of(Objects.requireNonNullElse(Json.MAPPER.readValue(body, TokenRequest.class),
                        TokenRequest.EMPTY));
            } catch (JacksonException e) {
                return Optional.empty();
            }
        }
        String form = contentType.equals("application/x-www-form-urlencoded") ? new String(body, StandardCharsets.UTF_8) : "";
        if (!UrlText.isValidQuery(form) || !UrlText.isValidQuery(request.getQueryString())) {
            return Optional.empty();
        }
        return Optional.of(new Form(UrlText.parseQuery(form), UrlText.parseQuery(request.getQueryString())).toRequest());
    }

    private record Form(Map<String, List<String>> body, Map<String, List<String>> query) {
        /** The body wins over the query string. */
        String first(String name) {
            return body.getOrDefault(name, query.getOrDefault(name, List.of(""))).getFirst();
        }

        TokenRequest toRequest() {
            return new TokenRequest(first("grant_type"), first("device_code"), first("refresh_token"), first("client_id"),
                    first("code"), first("code_verifier"), first("redirect_uri"), first("resource"));
        }
    }
}
