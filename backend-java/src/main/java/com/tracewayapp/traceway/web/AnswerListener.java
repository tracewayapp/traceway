package com.tracewayapp.traceway.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * An interceptor that finishes a request before the client has the answer. Spring calls {@code afterCompletion} when the answer
 * was sent, so the next request of the same client could be faster than what it does. That remains for answers that are not
 * written by a converter, such as streams. An implementation is a {@code @ControllerAdvice}.
 */
public abstract class AnswerListener implements HandlerInterceptor, ResponseBodyAdvice<Object> {
    /** The status is known now. Called once or twice for a request. */
    protected abstract void answering(HttpServletRequest request, int status);

    @Override
    public final boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converter) {
        return true;
    }

    @Override
    public final @Nullable Object beforeBodyWrite(@Nullable Object body, MethodParameter returnType, MediaType contentType,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        answering(((ServletServerHttpRequest) request).getServletRequest(),
                ((ServletServerHttpResponse) response).getServletResponse().getStatus());
        return body;
    }

    @Override
    public final void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
            @Nullable Exception error) {
        answering(request, response.getStatus());
    }
}
