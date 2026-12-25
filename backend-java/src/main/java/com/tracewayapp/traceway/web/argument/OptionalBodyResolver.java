package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.json.Json;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import tools.jackson.core.JacksonException;

/** Reads the {@link OptionalBody} parameters, which are never null. */
@Component
class OptionalBodyResolver implements HandlerMethodArgumentResolver {
    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(OptionalBody.class);
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest request,
            WebDataBinderFactory binders) {
        Class<?> type = parameter.getParameterType();
        Object body = null;
        try {
            body = Json.decode(request.getNativeRequest(HttpServletRequest.class).getInputStream().readAllBytes(), type);
        } catch (IOException | JacksonException e) {
            // What it says only helps, so the request is answered without it.
        }
        return body == null ? Json.decode("{}", type) : body;
    }
}
