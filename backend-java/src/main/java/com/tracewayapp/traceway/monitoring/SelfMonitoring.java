package com.tracewayapp.traceway.monitoring;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.net.HostPort;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * {@code middleware.SelfMonitoring}: a server span per request, with the attributes Go's gin instrumentation gives it.
 *
 * <p>Requests that carry the monitoring project's own token are never traced: they are this server's exports, and
 * tracing them would report every report back to itself without end.
 */
public final class SelfMonitoring implements Handler {
    private static final String GIN_SCOPE = "go.opentelemetry.io/contrib/instrumentation/github.com/gin-gonic/gin/otelgin";
    private static final String GIN_SCOPE_VERSION = "0.72.0";
    private static final TextMapPropagator PROPAGATOR =
            TextMapPropagator.composite(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance());

    private static final Set<String> KNOWN_METHODS =
            Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "CONNECT", "OPTIONS", "TRACE");

    private static final Set<String> UNTRACED_ROUTES = Set.of(
            "/assets/*filepath", "/_app/*filepath", "/favicon.ico", "/robots.txt",
            // Held open for up to 25 s by design: as endpoint samples they would dominate every latency percentile.
            "/api/runners/poll",
            // Every browser polls for configuration.
            "/api/otel/v1/opamp");

    /**
     * Ingest requests stay endpoints, but their statements are not traced: they grow with customer traffic, and
     * {@code traceway.ingest.batch.*} already times the writes.
     */
    private static final Set<String> INGEST_ROUTES = Set.of("/api/report", "/api/recordings", "/api/profiles/ingest",
            "/api/otel/v1/traces", "/api/otel/v1/metrics", "/api/otel/v1/logs", "/api/otel/v1development/profiles");

    private static final TextMapGetter<Ctx> HEADERS = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Ctx c) {
            return c.requestHeaders().keySet();
        }

        @Override
        public String get(Ctx c, String key) {
            String value = c.header(key);
            return value.isEmpty() ? null : value;
        }
    };

    private final String selfAuthorization;
    private final Tracer tracer;
    private final String serverAddress;

    public SelfMonitoring(String selfToken) {
        this.selfAuthorization = "Bearer " + selfToken;
        this.tracer = Monitoring.telemetry().tracer(GIN_SCOPE, GIN_SCOPE_VERSION);
        this.serverAddress = Monitoring.serviceName();
    }

    @Override
    public void handle(Ctx c) throws Exception {
        if (!INGEST_ROUTES.contains(c.fullPath())) {
            serve(c);
            return;
        }
        long start = System.nanoTime();
        int status = 500;
        try {
            serve(c);
            status = c.responseStatus();
        } finally {
            IngestMetrics.outcome(c.fullPath(), status, System.nanoTime() - start);
        }
    }

    private void serve(Ctx c) throws Exception {
        if (!traced(c)) {
            c.next();
            return;
        }
        Span span = tracer.spanBuilder(spanName(c))
                .setParent(PROPAGATOR.extract(Context.root(), c, HEADERS))
                .setSpanKind(SpanKind.SERVER)
                .setAllAttributes(requestAttributes(c))
                .startSpan();
        try (Scope _ = span.makeCurrent(); Scope _ = INGEST_ROUTES.contains(c.fullPath()) ? Monitoring.withoutStatements() : Scope.noop()) {
            c.next();
            for (Throwable error : c.errors()) {
                Monitoring.record(span, error);
            }
        } catch (Exception | Error e) {
            Monitoring.record(span, e);
            Log.logf("ERROR: panic recovered: %s", StackTraces.format(e));
            if (c.written()) {
                c.abort();
            } else {
                c.abortWithStatus(500);
            }
        } finally {
            describeResponse(c, span);
            span.end();
        }
    }

    private boolean traced(Ctx c) {
        String route = c.fullPath();
        if (c.header("Authorization").equals(selfAuthorization) || route.isEmpty() || UNTRACED_ROUTES.contains(route)) {
            return false;
        }
        return !(c.method().equals("GET") && (route.equals("/mcp") || route.startsWith("/mcp/")));
    }

    private static String spanName(Ctx c) {
        String method = c.method().toUpperCase(Locale.ROOT);
        return (KNOWN_METHODS.contains(method) ? method : "HTTP") + " " + c.fullPath();
    }

    private Attributes requestAttributes(Ctx c) {
        AttributesBuilder a = Attributes.builder();
        HostPort service = HostPort.split(serverAddress);
        a.put("server.address", service == null ? serverAddress : service.host());
        String method = c.method().toUpperCase(Locale.ROOT);
        a.put("http.request.method", KNOWN_METHODS.contains(method) ? method : "_OTHER");
        if (!KNOWN_METHODS.contains(c.method())) {
            a.put("http.request.method_original", c.method());
        }
        a.put("url.scheme", c.tls() ? "https" : "http");
        int port = port(service != null ? service : HostPort.split(c.host()));
        if (port > 0 && port != (c.tls() ? 443 : 80)) {
            a.put("server.port", port);
        }
        a.put("network.peer.address", c.remoteIP());
        a.put("network.peer.port", c.remotePort());
        if (!c.header("User-Agent").isEmpty()) {
            a.put("user_agent.original", c.header("User-Agent"));
        }
        String client = c.clientIP();
        a.put("client.address", client.isEmpty() ? c.remoteIP() : client);
        // A path parameter named token is a credential, so the route stands in for the path.
        a.put("url.path", c.fullPath().contains(":token") ? c.fullPath() : c.path());
        a.put("network.protocol.version", c.protocolVersion());
        a.put("http.route", c.fullPath());
        return a.build();
    }

    private static int port(HostPort hostPort) {
        try {
            return hostPort == null ? -1 : Integer.parseInt(hostPort.port());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void describeResponse(Ctx c, Span span) {
        int status = c.responseStatus();
        span.setAttribute("http.response.status_code", status);
        long size = c.responseSize();
        if (size > 0) {
            span.setAttribute("http.response.body.size", size);
        }
        // A stream lasts as long as the client listens, so it is kept out of latency percentiles.
        if (c.responseHeaders().get("Content-Type").strip().toLowerCase(Locale.ROOT).startsWith("text/event-stream")) {
            span.setAttribute("traceway.is_stream", true);
        }
        if (status < 100 || status >= 600) {
            span.setStatus(StatusCode.ERROR, "Invalid HTTP status code " + status);
        } else if (status >= 500) {
            span.setStatus(StatusCode.ERROR, "");
        }
        List<Throwable> errors = c.errors();
        if (!errors.isEmpty()) {
            span.setStatus(StatusCode.ERROR, numbered(errors));
            span.setAttribute("error.type", errors.size() == 1 ? StackTraces.type(errors.getFirst()) : "_OTHER");
        }
    }

    /** {@code c.Errors.String()}. */
    private static String numbered(List<Throwable> errors) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < errors.size(); i++) {
            text.append(String.format("Error #%02d: %s\n", i + 1, StackTraces.message(errors.get(i))));
        }
        return text.toString();
    }
}
