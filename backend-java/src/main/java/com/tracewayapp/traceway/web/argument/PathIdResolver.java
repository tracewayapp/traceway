package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.util.TextFormat;
import com.tracewayapp.traceway.util.Uuids;
import com.tracewayapp.traceway.web.RoutePattern;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** Reads the {@link PathId} parameters: an {@code int} or a {@link UUID}. */
@Component
class PathIdResolver implements HandlerMethodArgumentResolver {
    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(PathId.class);
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest request,
            WebDataBinderFactory binders) {
        String text = RoutePattern.variable(request.getNativeRequest(HttpServletRequest.class), parameter.getParameterName());
        PathId wanted = parameter.getParameterAnnotation(PathId.class);
        Object id = parameter.getParameterType() == UUID.class ? Uuids.parse(text) : TextFormat.atoi(text);
        if (id == null || id instanceof Integer number && number < wanted.min()) {
            throw ApiException.badRequest("Invalid " + wanted.value());
        }
        return id;
    }
}
