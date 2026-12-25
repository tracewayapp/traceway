package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.validation.RequestValidator;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.error.ApiExceptionHandler;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.core.MethodParameter;
import org.springframework.core.ResolvableType;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** Reads the {@link DeferredBody} parameters off the wire, so that no transaction waits for a slow client. */
@Component
class DeferredBodyResolver implements HandlerMethodArgumentResolver {
    private final RequestValidator validator;

    DeferredBodyResolver(RequestValidator validator) {
        this.validator = validator;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType() == DeferredBody.class;
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest request,
            WebDataBinderFactory binders) {
        try {
            byte[] json = ApiRequest.of(request.getNativeRequest(HttpServletRequest.class)).body().buffer();
            return new DeferredBody<>(json, ResolvableType.forMethodParameter(parameter).getGeneric().getType(), validator);
        } catch (IOException e) {
            throw ApiExceptionHandler.refusal(e);
        }
    }
}
