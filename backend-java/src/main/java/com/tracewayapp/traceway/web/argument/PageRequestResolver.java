package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.util.IntegerText;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/** Reads a {@link PageRequest} from the query string, where a value out of range becomes the nearest one in it. */
@Component
class PageRequestResolver implements HandlerMethodArgumentResolver {
    private static final int DEFAULT_SIZE = 25;

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType() == PageRequest.class && !parameter.hasParameterAnnotation(RequestBody.class);
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container, NativeWebRequest request,
            WebDataBinderFactory binders) {
        long page = Math.max(1, number(request.getParameter("page"), 1));
        long size = number(request.getParameter("pageSize"), DEFAULT_SIZE);
        return new PageRequest(page, size < 1 ? DEFAULT_SIZE : (int) Math.min(size, PageRequest.MAX_SIZE));
    }

    private static long number(String text, long absent) {
        try {
            return text == null ? absent : IntegerText.parse(text, 10);
        } catch (IntegerText.NumberException e) {
            return e.nearest();
        }
    }
}
