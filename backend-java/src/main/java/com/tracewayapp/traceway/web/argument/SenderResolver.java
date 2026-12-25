package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.services.clientmetrics.Sender;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** Gives controllers the {@link Sender} of a request. */
@Component
class SenderResolver implements HandlerMethodArgumentResolver {
    private final ClientIp clientIp;

    SenderResolver(ClientIp clientIp) {
        this.clientIp = clientIp;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType() == Sender.class;
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest request,
            WebDataBinderFactory binders) {
        ApiRequest api = ApiRequest.of(request.getNativeRequest(HttpServletRequest.class));
        return new Sender(clientIp.resolve(api), api::header);
    }
}
