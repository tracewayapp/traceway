package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.json.Json;
import java.time.Instant;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** Reads the {@link TimeParam} parameters, each an {@link Instant}. */
@Component
class TimeParamResolver implements HandlerMethodArgumentResolver {
    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(TimeParam.class);
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest request,
            WebDataBinderFactory binders) {
        String text = request.getParameter(parameter.getParameterName());
        try {
            return text == null ? null : Json.parseTime(text).toInstant();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
