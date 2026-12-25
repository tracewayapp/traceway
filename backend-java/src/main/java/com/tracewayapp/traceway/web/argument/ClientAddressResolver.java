package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** Resolves the {@link ClientAddress} parameters. */
@Component
class ClientAddressResolver implements HandlerMethodArgumentResolver {
    private final ClientIp clientIp;

    ClientAddressResolver(ClientIp clientIp) {
        this.clientIp = clientIp;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(ClientAddress.class);
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest request,
            WebDataBinderFactory binders) {
        return clientIp.resolve(ApiRequest.of(request.getNativeRequest(HttpServletRequest.class)));
    }
}
