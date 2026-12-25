package com.tracewayapp.traceway.security;

import com.tracewayapp.traceway.error.TooManyRequestsException;
import com.tracewayapp.traceway.util.FixedWindow;
import com.tracewayapp.traceway.web.AnswerListener;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.ClientIp;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.RateLimited;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.method.HandlerMethod;

/**
 * Lets a request through to its controller when it meets what the annotations of the endpoint ask for: {@link MaxBody},
 * {@link RateLimited} and a {@link Credential}. Everything else is refused before the body is read.
 */
@ControllerAdvice
public class AccessInterceptor extends AnswerListener {
    private final Authentication authentication;
    private final Membership membership;
    private final AgentGate agentGate;
    private final ProjectTokens projectTokens;
    private final SetupTokens setupTokens;
    private final RunnerSecrets runnerSecrets;
    private final HealthTokens healthTokens;
    private final ClientIp clientIp;
    private final Map<Method, List<Consumer<ApiRequest>>> checks = new ConcurrentHashMap<>();

    AccessInterceptor(Authentication authentication, Membership membership, AgentGate agentGate, ProjectTokens projectTokens,
            SetupTokens setupTokens, RunnerSecrets runnerSecrets, HealthTokens healthTokens, ClientIp clientIp) {
        this.authentication = authentication;
        this.membership = membership;
        this.agentGate = agentGate;
        this.projectTokens = projectTokens;
        this.setupTokens = setupTokens;
        this.runnerSecrets = runnerSecrets;
        this.healthTokens = healthTokens;
        this.clientIp = clientIp;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (handler instanceof HandlerMethod endpoint) {
            ApiRequest api = ApiRequest.of(request);
            checks.computeIfAbsent(endpoint.getMethod(), _ -> checksOf(endpoint)).forEach(check -> check.accept(api));
        }
        return true;
    }

    /** The answer is known now, which the audit log of the agents records. */
    @Override
    protected void answering(HttpServletRequest request, int status) {
        agentGate.answered(ApiRequest.of(request), status);
    }

    private List<Consumer<ApiRequest>> checksOf(HandlerMethod endpoint) {
        List<Consumer<ApiRequest>> all = new ArrayList<>();
        MaxBody maxBody = endpoint.getMethodAnnotation(MaxBody.class);
        if (maxBody == null) {
            maxBody = endpoint.getBeanType().getAnnotation(MaxBody.class);
        }
        long bytes = maxBody == null ? MaxBody.DEFAULT : maxBody.value();
        all.add(request -> request.body().limit(bytes));
        RateLimited limit = endpoint.getMethodAnnotation(RateLimited.class);
        if (limit != null && limit.by() == RateLimited.Client.ADDRESS) {
            all.add(limited(limit, clientIp::resolve));
        }
        all.addAll(credentialChecks(endpoint));
        if (limit != null && limit.by() == RateLimited.Client.USER) {
            all.add(limited(limit, request -> String.valueOf(Caller.userId(request))));
        }
        return all;
    }

    private static Consumer<ApiRequest> limited(RateLimited limit, Function<ApiRequest, String> client) {
        FixedWindow window = new FixedWindow(limit.calls(), Duration.ofMinutes(limit.minutes()));
        return request -> refuseUnlessZero(window.take(client.apply(request)));
    }

    /** @param wait how long the client has to wait, zero when it does not */
    public static void refuseUnlessZero(Duration wait) {
        if (!wait.isZero()) {
            throw new TooManyRequestsException(wait);
        }
    }

    private List<Consumer<ApiRequest>> credentialChecks(HandlerMethod endpoint) {
        AnnotatedElement rules = hasCredential(endpoint.getMethod()) ? endpoint.getMethod() : endpoint.getBeanType();
        List<Consumer<ApiRequest>> all = new ArrayList<>();
        when(rules, SignedIn.class, _ -> {
            all.add(endpoint.getBeanType().isAnnotationPresent(BasicCredentials.class) ? authentication::authenticateBasic
                    : authentication::authenticate);
            AgentAccess agentAccess = endpoint.getMethodAnnotation(AgentAccess.class);
            all.add(request -> agentGate.authorize(request, agentAccess));
        });
        when(rules, ProjectAccess.class, access -> {
            all.add(membership::requireProject);
            if (access.write()) {
                all.add(membership::requireWrite);
            }
        });
        when(rules, OrganizationAccess.class, access ->
                all.add(access.admin() ? membership::requireAdmin : membership::requireMember));
        when(rules, IngestToken.class, _ -> all.add(projectTokens::requireIngestToken));
        when(rules, UploadToken.class, _ -> all.add(projectTokens::requireUploadToken));
        when(rules, SetupToken.class, _ -> all.add(setupTokens::require));
        when(rules, RunnerSecret.class, _ -> all.add(runnerSecrets::require));
        when(rules, HealthToken.class, _ -> all.add(healthTokens::require));
        return all;
    }

    private static <A extends Annotation> void when(AnnotatedElement rules, Class<A> type, Consumer<A> present) {
        A annotation = AnnotatedElementUtils.findMergedAnnotation(rules, type);
        if (annotation != null) {
            present.accept(annotation);
        }
    }

    /** Whether the method or type says itself who may call it. */
    public static boolean hasCredential(AnnotatedElement element) {
        return AnnotatedElementUtils.isAnnotated(element, Credential.class);
    }
}
