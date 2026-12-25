package com.tracewayapp.traceway.web.limits;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.web.ApiRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** Gives controllers the {@link UploadBody} of a request. */
@Component
class UploadBodyResolver implements HandlerMethodArgumentResolver {
    private final long maxBytes;

    UploadBodyResolver(Config config) {
        this.maxBytes = config.server().maxReportBytes();
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType() == UploadBody.class;
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest request,
            WebDataBinderFactory binders) {
        return new UploadBody(ApiRequest.of(request.getNativeRequest(HttpServletRequest.class)), maxBytes);
    }
}
