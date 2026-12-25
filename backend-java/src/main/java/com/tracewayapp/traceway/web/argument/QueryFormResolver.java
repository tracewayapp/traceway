package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.query.api.QueryForm;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.BodyErrors;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * Resolves the {@link QueryForm} parameters. Clients of the Prometheus and Loki APIs send a query that is too long for a URL as
 * a form, which no other endpoint reads.
 */
@Component
class QueryFormResolver implements HandlerMethodArgumentResolver {
    private static final String FORM = "application/x-www-form-urlencoded";

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType() == QueryForm.class;
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest web,
            WebDataBinderFactory binders) throws BodyErrors.MaxBytesException {
        ApiRequest request = ApiRequest.of(web.getNativeRequest(HttpServletRequest.class));
        return QueryForm.of(sendsForm(request) ? body(request) : "", request.getQueryString());
    }

    private static boolean sendsForm(ApiRequest request) {
        String type = request.header(HttpHeaders.CONTENT_TYPE).split(";", 2)[0].trim();
        return HttpMethod.POST.matches(request.getMethod()) && type.equalsIgnoreCase(FORM);
    }

    private static String body(ApiRequest request) throws BodyErrors.MaxBytesException {
        try {
            return new String(request.body().buffer(), StandardCharsets.UTF_8);
        } catch (BodyErrors.MaxBytesException e) {
            throw e;
        } catch (IOException e) {
            throw QueryForm.unreadable(e.getMessage());
        }
    }
}
