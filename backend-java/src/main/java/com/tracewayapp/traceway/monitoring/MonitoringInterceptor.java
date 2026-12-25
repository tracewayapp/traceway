package com.tracewayapp.traceway.monitoring;

import com.tracewayapp.traceway.app.ServerOptions;
import com.tracewayapp.traceway.net.HostPort;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.ClientIp;
import com.tracewayapp.traceway.web.RoutePattern;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.eclipse.jetty.ee11.servlet.ServletContextRequest;
import org.eclipse.jetty.server.Response;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Records every request to the API as a span of the project the server reports itself to. The server's own exports are left
 * out: a span for each of them would be exported in turn.
 */
@Component
public class MonitoringInterceptor implements HandlerInterceptor {
    /** The names the spans have always had, so the endpoints of the monitoring project keep their history. */
    private static final String SCOPE = "go.opentelemetry.io/contrib/instrumentation/github.com/gin-gonic/gin/otelgin";
    private static final String SCOPE_VERSION = "0.72.0";
    private static final String RECORDING = MonitoringInterceptor.class.getName();
    private static final TextMapPropagator PROPAGATOR =
            TextMapPropagator.composite(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance());
    private static final Set<String> KNOWN_METHODS =
            Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "CONNECT", "OPTIONS", "TRACE");
    private static final Set<String> UNTRACED_ROUTES = Set.of(
            // Held open for up to 25 s by design: as endpoint samples they would dominate every latency percentile.
            "/api/runners/poll",
            // Every browser polls for configuration.
            "/api/otel/v1/opamp");
    /** Their statements grow with the traffic of customers, so they get no spans. */
    private static final Set<String> INGEST_ROUTES = Set.of("/api/report", "/api/recordings", "/api/profiles/ingest",
            "/api/otel/v1/traces", "/api/otel/v1/metrics", "/api/otel/v1/logs", "/api/otel/v1development/profiles");
    private static final TextMapGetter<HttpServletRequest> HEADERS = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(HttpServletRequest request) {
            return Collections.list(request.getHeaderNames());
        }

        @Override
        public String get(HttpServletRequest request, String key) {
            return request.getHeader(key);
        }
    };

    private final String selfAuthorization;
    private final ClientIp clientIp;

    MonitoringInterceptor(ServerOptions options, ClientIp clientIp) {
        this.selfAuthorization = "Bearer " + options.selfMonitoringToken();
        this.clientIp = clientIp;
    }

    private record Recording(Span span, Scope current, Scope withoutStatements) {
        void leave() {
            withoutStatements.close();
            current.close();
        }
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String route = RoutePattern.of(request);
        if (!traced(request, route, handler)) {
            return true;
        }
        Span span = Monitoring.telemetry().tracer(SCOPE, SCOPE_VERSION).spanBuilder(spanName(request, route))
                .setParent(PROPAGATOR.extract(Context.root(), request, HEADERS))
                .setSpanKind(SpanKind.SERVER)
                .setAllAttributes(attributes(ApiRequest.of(request), route))
                .startSpan();
        Scope current = span.makeCurrent();
        request.setAttribute(RECORDING, new Recording(span, current,
                INGEST_ROUTES.contains(route) ? Monitoring.withoutStatements() : Scope.noop()));
        return true;
    }

    private boolean traced(HttpServletRequest request, String route, Object handler) {
        return Monitoring.enabled() && handler instanceof HandlerMethod method
                && method.getBeanType().isAnnotationPresent(RestController.class)
                && !UNTRACED_ROUTES.contains(route)
                && !selfAuthorization.equals(request.getHeader(HttpHeaders.AUTHORIZATION))
                && !(request.getMethod().equals("GET") && (route.equals("/mcp") || route.startsWith("/mcp/")));
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception error) {
        String route = RoutePattern.of(request);
        if (request.getAttribute(RECORDING) instanceof Recording recording) {
            recording.leave();
            describe(recording.span(), ApiRequest.of(request), response);
            recording.span().end();
        }
        if (INGEST_ROUTES.contains(route)) {
            IngestMetrics.outcome(route, response.getStatus(), ApiRequest.of(request).elapsedNanos());
        }
    }

    private static String spanName(HttpServletRequest request, String route) {
        String method = request.getMethod().toUpperCase(Locale.ROOT);
        return (KNOWN_METHODS.contains(method) ? method : "HTTP") + " " + route;
    }

    private Attributes attributes(ApiRequest request, String route) {
        AttributesBuilder a = Attributes.builder();
        String serverAddress = Monitoring.serviceName();
        HostPort service = HostPort.split(serverAddress);
        a.put("server.address", service == null ? serverAddress : service.host());
        String method = request.getMethod().toUpperCase(Locale.ROOT);
        a.put("http.request.method", KNOWN_METHODS.contains(method) ? method : "_OTHER");
        if (!KNOWN_METHODS.contains(request.getMethod())) {
            a.put("http.request.method_original", request.getMethod());
        }
        a.put("url.scheme", request.getScheme());
        int port = port(service != null ? service : HostPort.split(request.header(HttpHeaders.HOST)));
        if (port > 0 && port != (request.isSecure() ? 443 : 80)) {
            a.put("server.port", port);
        }
        a.put("network.peer.address", request.remoteAddress());
        a.put("network.peer.port", request.getRemotePort());
        String agent = request.header(HttpHeaders.USER_AGENT);
        if (!agent.isEmpty()) {
            a.put("user_agent.original", agent);
        }
        String client = clientIp.resolve(request);
        a.put("client.address", client.isEmpty() ? request.remoteAddress() : client);
        // A path parameter named token is a credential, so the route stands in for the path.
        a.put("url.path", route.contains(":token") ? route : request.getServletPath());
        a.put("network.protocol.version", request.getProtocol().substring(request.getProtocol().indexOf('/') + 1));
        a.put("http.route", route);
        return a.build();
    }

    private static int port(HostPort hostPort) {
        try {
            return hostPort == null ? -1 : Integer.parseInt(hostPort.port());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void describe(Span span, ApiRequest request, HttpServletResponse response) {
        request.errors().forEach(error -> Monitoring.record(span, error));
        int status = response.getStatus();
        span.setAttribute("http.response.status_code", status);
        long size = Response.getContentBytesWritten(ServletContextRequest.getServletContextRequest(request).getServletContextResponse());
        if (size > 0) {
            span.setAttribute("http.response.body.size", size);
        }
        // A stream lasts as long as the client listens, so it is kept out of latency percentiles.
        String type = response.getContentType();
        if (type != null && type.strip().toLowerCase(Locale.ROOT).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE)) {
            span.setAttribute("traceway.is_stream", true);
        }
        if (status >= 500) {
            span.setStatus(StatusCode.ERROR, "");
        }
        List<Throwable> errors = request.errors();
        if (!errors.isEmpty()) {
            span.setStatus(StatusCode.ERROR, numbered(errors));
            span.setAttribute("error.type", errors.size() == 1 ? StackTraces.type(errors.getFirst()) : "_OTHER");
        }
    }

    private static String numbered(List<Throwable> errors) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < errors.size(); i++) {
            text.append(String.format("Error #%02d: %s%n", i + 1, StackTraces.message(errors.get(i))));
        }
        return text.toString();
    }
}
