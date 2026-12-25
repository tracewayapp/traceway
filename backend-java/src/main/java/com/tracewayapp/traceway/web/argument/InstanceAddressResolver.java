package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.services.projects.InstanceUrl;
import com.tracewayapp.traceway.web.ApiRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** Resolves the {@link InstanceAddress} parameters. */
@Component
class InstanceAddressResolver implements HandlerMethodArgumentResolver {
    private final InstanceUrl instanceUrl;

    InstanceAddressResolver(InstanceUrl instanceUrl) {
        this.instanceUrl = instanceUrl;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(InstanceAddress.class);
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest request,
            WebDataBinderFactory binders) {
        return instanceUrl.of(ApiRequest.of(request.getNativeRequest(HttpServletRequest.class)).origin());
    }
}
