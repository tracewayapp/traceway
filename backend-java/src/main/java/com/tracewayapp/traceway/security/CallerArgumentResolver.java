package com.tracewayapp.traceway.security;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.synthetics.SyntheticRunner;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** Gives controllers what {@link AccessInterceptor} found out about the caller. */
@Component
class CallerArgumentResolver implements HandlerMethodArgumentResolver {
    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return attribute(parameter) != null;
    }

    private static String attribute(MethodParameter parameter) {
        Class<?> type = parameter.getParameterType();
        if (parameter.hasParameterAnnotation(CurrentUser.class)) {
            return type == BearerIdentity.class ? Caller.IDENTITY : Caller.USER_ID;
        }
        if (parameter.hasParameterAnnotation(CurrentProject.class)) {
            return type == Project.class ? Caller.PROJECT : Caller.PROJECT_ID;
        }
        if (parameter.hasParameterAnnotation(CurrentOrganization.class)) {
            return Caller.ORGANIZATION_ID;
        }
        return type == SyntheticRunner.class ? Caller.RUNNER : null;
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest request,
            WebDataBinderFactory binders) {
        Object value = request.getNativeRequest(HttpServletRequest.class).getAttribute(attribute(parameter));
        if (value == null) {
            throw new IllegalStateException(parameter.getExecutable() + " asks for what its credential does not tell: " + parameter);
        }
        return value;
    }
}
