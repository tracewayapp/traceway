package com.tracewayapp.traceway.mcp.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.mcp.api.ApiClient;
import com.tracewayapp.traceway.mcp.api.ApiTransport;
import com.tracewayapp.traceway.mcp.catalog.Catalog;
import com.tracewayapp.traceway.mcp.json.JsonReadException;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.mcp.json.SegmentJson;
import com.tracewayapp.traceway.mcp.tools.ToolCall;
import com.tracewayapp.traceway.util.IpAddresses;
import com.tracewayapp.traceway.util.Quoting;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.RequestBody;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MCP's Streamable HTTP transport with sessions: POST brings messages and streams their answers as events, GET holds a
 * stream open for messages of the server (which has none to send), DELETE ends a session.
 */
public final class StreamableHttp {
    /** @param shuttingDown ends the streams that would hold the server up */
    public record Options(boolean write, ApiTransport api, Duration idleTimeout, Duration keepAlive,
            BooleanSupplier shuttingDown) {
        public static Options of(boolean write, ApiTransport api, BooleanSupplier shuttingDown) {
            return new Options(write, api, Duration.ofHours(1), Duration.ofSeconds(30), shuttingDown);
        }
    }

    private static final int MAX_BODY = 4 << 20;
    private static final Duration WATCH = Duration.ofSeconds(1);
    private static final String SESSION = "Mcp-Session-Id";
    private static final String VERSION = "Mcp-Protocol-Version";
    private static final String LAST_EVENT = "Last-Event-ID";
    private static final String SUBSCRIPTION_KEY = "io.modelcontextprotocol/subscriptionId";
    private static final Pattern MEDIA_TYPE_PARAMETER = Pattern.compile(
            "\\s*;\\s*([^\\s()<>@,;:\\\\\"/\\[\\]?=]+)\\s*=\\s*([^\\s()<>@,;:\\\\\"/\\[\\]?=]+|\"(?:\\\\.|[^\"\\\\])*\")");

    private final Options options;
    private final Sessions sessions = new Sessions();

    public StreamableHttp(Options options) {
        this.options = options;
    }

    /** One HTTP request and its answer. */
    private record Exchange(ApiRequest request, HttpServletResponse response, McpClient client) {
        String header(String name) {
            return request.header(name);
        }
    }

    public void handle(ApiRequest request, HttpServletResponse response, McpClient client)
            throws HttpRefusal, IOException, InterruptedException {
        refuseForeignHost(request);
        Exchange exchange = new Exchange(request, response, client);
        switch (request.getMethod()) {
            case "GET" -> get(exchange);
            case "POST" -> post(exchange);
            case "DELETE" -> delete(exchange);
            default -> throw HttpRefusal.text(405, "Method Not Allowed");
        }
    }

    // ---- what every request has to bring -----------------------------------------------------------------------

    /** A browser page that rebinds its name to this machine sends its own name as the host. */
    private static void refuseForeignHost(ApiRequest request) throws HttpRefusal {
        String host = request.header("Host");
        if (loopback(request.remoteAddress()) && !loopback(withoutPort(host))) {
            throw HttpRefusal.text(403, "Forbidden: invalid Host header " + Quoting.quote(host));
        }
    }

    private static String withoutPort(String host) {
        int colon = host.lastIndexOf(':');
        if (host.startsWith("[") && host.lastIndexOf("]:") == colon - 1 && colon > 0) {
            return host.substring(1, colon - 1);
        }
        if (colon >= 0 && host.indexOf(':') == colon) {
            return host.substring(0, colon);
        }
        return host.replaceAll("^[\\[\\]]+|[\\[\\]]+$", "");
    }

    private static boolean loopback(String host) {
        if (host.equalsIgnoreCase("localhost")) {
            return true;
        }
        byte[] address = IpAddresses.parse(host);
        try {
            return address != null && InetAddress.getByAddress(address).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static boolean accepts(ApiRequest request, String type, String wildcard) {
        for (String value : Collections.list(request.getHeaders("Accept"))) {
            for (String token : value.split(",")) {
                int parameters = token.indexOf(';');
                String accepted = (parameters < 0 ? token : token.substring(0, parameters)).trim().toLowerCase(Locale.ROOT);
                if (accepted.equals(type) || accepted.equals(wildcard) || accepted.equals("*/*")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** A media type with a malformed parameter, or one given twice, is none. */
    private static boolean isJson(String contentType) {
        int end = contentType.indexOf(';') < 0 ? contentType.length() : contentType.indexOf(';');
        if (!contentType.substring(0, end).trim().equalsIgnoreCase("application/json")) {
            return false;
        }
        Map<String, String> parameters = new HashMap<>();
        Matcher parameter = MEDIA_TYPE_PARAMETER.matcher(contentType);
        while (parameter.region(end, contentType.length()).lookingAt()) {
            String earlier = parameters.put(parameter.group(1).toLowerCase(Locale.ROOT), parameter.group(2));
            if (earlier != null && !earlier.equals(parameter.group(2))) {
                return false;
            }
            end = parameter.end();
        }
        String rest = contentType.substring(end).trim();
        return rest.isEmpty() || rest.equals(";");
    }

    private static boolean acceptsEvents(ApiRequest request) {
        return accepts(request, "text/event-stream", "text/*");
    }

    private Session session(Exchange exchange) throws HttpRefusal {
        String id = exchange.header(SESSION);
        if (id.isEmpty()) {
            throw HttpRefusal.text(400, "Bad Request: " + exchange.request.getMethod() + " requires an " + SESSION + " header");
        }
        Session session = sessions.find(id);
        if (session == null) {
            throw HttpRefusal.text(404, "session not found");
        }
        if (session.userId != exchange.client.userId()) {
            throw HttpRefusal.text(403, "session user mismatch");
        }
        refuseUnknownVersion(exchange);
        return session;
    }

    /** A revision later than those known passes here and is refused per request, in a way its clients understand. */
    private static void refuseUnknownVersion(Exchange exchange) throws HttpRefusal {
        String version = exchange.header(VERSION);
        if (!version.isEmpty() && !Versions.KNOWN.contains(version) && !Versions.from(version, Versions.STATELESS)) {
            throw HttpRefusal.text(400, "Bad Request: Unsupported protocol version (supported versions: "
                    + String.join(",", Versions.KNOWN) + ")");
        }
    }

    // ---- GET and DELETE -----------------------------------------------------------------------------------------

    private void get(Exchange exchange) throws HttpRefusal, InterruptedException {
        if (!acceptsEvents(exchange.request)) {
            throw HttpRefusal.text(400, "Accept must contain 'text/event-stream' for GET requests");
        }
        Session session = session(exchange);
        refuseReplay(exchange);
        if (!session.openStream()) {
            throw HttpRefusal.text(409, "stream ID conflicts with ongoing stream");
        }
        try {
            EventStream.headers(exchange.response);
            exchange.request.disableIdleTimeout();
            OutputStream out = exchange.response.getOutputStream();
            out.write(": ok\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            while (session.live() && !exchange.request.clientGone() && !options.shuttingDown.getAsBoolean()) {
                Thread.sleep(WATCH);
            }
        } catch (IOException e) {
            // The client hung up.
        } finally {
            session.closeStream();
        }
    }

    /** Streams are not recorded, so there is nothing to resume. */
    private static void refuseReplay(Exchange exchange) throws HttpRefusal {
        String id = exchange.request.getHeader(LAST_EVENT);
        if (id == null) {
            return;
        }
        throw HttpRefusal.text(400, id.matches("[^_]*_\\+?[0-9]{1,18}") ? "stream replay unsupported"
                : "malformed Last-Event-ID " + Quoting.quote(id));
    }

    private void delete(Exchange exchange) throws HttpRefusal {
        sessions.close(session(exchange));
        exchange.response.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    // ---- POST ---------------------------------------------------------------------------------------------------

    private void post(Exchange exchange) throws HttpRefusal, InterruptedException {
        if (!isJson(exchange.header("Content-Type"))) {
            throw HttpRefusal.text(415, "Content-Type must be 'application/json'");
        }
        if (!accepts(exchange.request, "application/json", "application/*") || !acceptsEvents(exchange.request)) {
            throw HttpRefusal.text(400, "Accept must contain both 'application/json' and 'text/event-stream'");
        }
        if (!exchange.header(SESSION).isEmpty()) {
            Session session = session(exchange);
            session.startPost();
            try {
                post(exchange, session);
            } finally {
                session.endPost();
            }
            return;
        }
        refuseUnknownVersion(exchange);
        String instanceUrl = exchange.client.instanceUrl();
        McpServer server = new McpServer(Catalog.of(options.write, CloudInstance.matches(instanceUrl)), instanceUrl);
        post(exchange, new Session(Sessions.newId(), exchange.client.userId(), server, options.idleTimeout));
    }

    private void post(Exchange exchange, Session session) throws HttpRefusal, InterruptedException {
        HttpServletResponse response = exchange.response;
        List<Messages.Request> requests = requests(exchange);
        requests.stream().filter(request -> !request.call()).forEach(request -> notified(session, request));
        Map<Object, Messages.Request> calls = new LinkedHashMap<>();
        requests.stream().filter(Messages.Request::call).forEach(request -> calls.put(request.id(), request));
        if (calls.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_ACCEPTED);
            return;
        }
        EventStream.headers(response);
        for (Messages.Request call : calls.values()) {
            refuseUndiscoverable(session, call);
        }
        response.setHeader("X-Accel-Buffering", "no");
        if (requests.stream().anyMatch(request -> request.method().equals(Method.INITIALIZE.wire))) {
            response.setHeader(SESSION, session.id);
        }
        Object repeated = session.begin(calls.keySet());
        if (repeated != null) {
            throw HttpRefusal.rpc(400, repeated,
                    new RpcException(RpcException.INVALID_REQUEST, "duplicate in-flight request ID " + repeated));
        }
        exchange.request.disableIdleTimeout();
        try (EventStream events = new EventStream(exchange.request, response, options.keepAlive)) {
            for (Messages.Request call : calls.values()) {
                events.message(answer(exchange.client, session, call, events));
                session.end(call.id());
            }
        } finally {
            calls.keySet().forEach(session::end);
        }
    }

    /** The messages of the body, all of which this transport can take. */
    private static List<Messages.Request> requests(Exchange exchange) throws HttpRefusal {
        if (exchange.request.getHeader(LAST_EVENT) != null) {
            throw HttpRefusal.text(400, "can't send Last-Event-ID for POST request");
        }
        Messages.Body body;
        try {
            body = Messages.read(body(exchange.request.body()));
        } catch (Messages.MalformedException e) {
            throw HttpRefusal.text(400, "malformed payload: " + e.getMessage());
        }
        String header = exchange.header(VERSION);
        String version = header.isEmpty() ? Versions.UNSPECIFIED : header;
        if (body.batch() && Versions.from(version, Versions.WITHOUT_BATCHES)) {
            throw HttpRefusal.text(400, "JSON-RPC batching is not supported in " + Versions.WITHOUT_BATCHES
                    + " and later (request version: " + version + ")");
        }
        List<Messages.Request> requests = body.messages().stream()
                .filter(Messages.Request.class::isInstance).map(Messages.Request.class::cast).toList();
        for (Messages.Request request : requests) {
            refuseUnfit(request, version);
            refuseStateless(header, request, version);
        }
        if (!body.batch() && requests.size() == 1) {
            refuseMisnamed(exchange, requests.getFirst());
        }
        return requests;
    }

    private static byte[] body(RequestBody sent) throws HttpRefusal {
        sent.limit(MAX_BODY);
        byte[] body;
        try {
            body = sent.buffer();
        } catch (IOException e) {
            throw sent.tooLarge() ? HttpRefusal.text(413, "request body exceeds " + MAX_BODY + " bytes")
                    : HttpRefusal.text(400, "failed to read body");
        }
        if (body.length == 0) {
            throw HttpRefusal.text(400, "POST requires a non-empty body");
        }
        return body;
    }

    private static void refuseUnfit(Messages.Request request, String version) throws HttpRefusal {
        String name = Quoting.quote(request.method());
        Method method = Method.named(request.method());
        if (method == null) {
            String problem = "JSON RPC not handled: " + name + " unsupported";
            throw request.call() && Versions.from(version, Versions.STATELESS)
                    ? HttpRefusal.rpc(404, request.id(), new RpcException(RpcException.METHOD_NOT_FOUND, problem))
                    : HttpRefusal.text(400, problem);
        }
        if (method.params.notification() && request.call()) {
            throw HttpRefusal.text(400, "invalid request: unexpected id for " + name);
        }
        if (!method.params.notification() && !request.call()) {
            throw HttpRefusal.text(400, "invalid request: missing id for " + name);
        }
        if (method.params.required() && request.params() == null) {
            throw HttpRefusal.text(400, "invalid request: missing required \"params\"");
        }
    }

    /** Requests of the revision without sessions name it in their parameters, and are told what is served instead. */
    private static void refuseStateless(String header, Messages.Request request, String version) throws HttpRefusal {
        String named = namedVersion(request.params());
        if (named.isEmpty() && !(request.call() && Versions.from(version, Versions.STATELESS))) {
            return;
        }
        if (!request.method().equals(Method.DISCOVER.wire)) {
            throw HttpRefusal.rpc(400, request.id(), new RpcException(RpcException.UNSUPPORTED_VERSION,
                    "protocol version " + Quoting.quote(version) + " is not supported by this server",
                    new RpcException.VersionData(Versions.SERVED, version)));
        }
        if (header.isEmpty()) {
            throw mismatch(request, VERSION + " header is required for requests carrying \"" + Versions.META_KEY + "\"");
        }
        if (named.isEmpty()) {
            throw HttpRefusal.rpc(400, request.id(),
                    new RpcException(RpcException.INVALID_PARAMS,
                            "missing or invalid _meta field \"" + Versions.META_KEY + "\""));
        }
        if (!header.equals(named)) {
            throw mismatch(request, VERSION + " header " + Quoting.quote(header) + " does not match request "
                    + Versions.META_KEY + " " + Quoting.quote(named));
        }
    }

    private static HttpRefusal mismatch(Messages.Request request, String problem) {
        return HttpRefusal.rpc(400, request.id(), new RpcException(RpcException.HEADER_MISMATCH, problem));
    }

    private static String namedVersion(RawJson params) {
        return meta(params).get(Versions.META_KEY) instanceof String version ? version : "";
    }

    private static Map<?, ?> meta(RawJson params) {
        try {
            Map<String, Object> object = params == null ? null : SegmentJson.read(params.bytes()).decodeObject();
            return object != null && object.get("_meta") instanceof Map<?, ?> meta ? meta : Map.of();
        } catch (JsonReadException e) {
            return Map.of();
        }
    }

    /** Only a client that speaks the revision without sessions expects an HTTP status with these errors. */
    private static void refuseUndiscoverable(Session session, Messages.Request request) throws HttpRefusal {
        if (!discovers(request)) {
            return;
        }
        try {
            session.server.discover(meta(request.params()));
        } catch (RpcException e) {
            if (e.error().code() == RpcException.UNSUPPORTED_VERSION || !session.initialized()) {
                throw HttpRefusal.rpc(400, request.id(), e);
            }
        }
    }

    /** A revision with sessions has no such method. */
    private static boolean discovers(Messages.Request request) {
        String version = namedVersion(request.params());
        return request.method().equals(Method.DISCOVER.wire) && !version.isEmpty() && !Versions.SERVED.contains(version);
    }

    private static void refuseMisnamed(Exchange exchange, Messages.Request request) throws HttpRefusal {
        if (!Versions.from(exchange.header(VERSION), Versions.STATELESS)) {
            return;
        }
        String named = exchange.header("Mcp-Method");
        if (named.isEmpty() && request.call()) {
            throw mismatch(request, "missing required Mcp-Method header");
        }
        if (!named.isEmpty() && !named.equals(request.method())) {
            throw mismatch(request, "header mismatch: Mcp-Method header value '" + named + "' does not match body value '"
                    + request.method() + "'");
        }
    }

    // ---- messages -----------------------------------------------------------------------------------------------

    private static void notified(Session session, Messages.Request notification) {
        if (Method.named(notification.method()) != Method.CANCELLED || notification.withoutParams()) {
            return;
        }
        try {
            Object id = SegmentJson.decode(notification.params().bytes(), Method.Cancelled.class).requestId();
            session.cancel(id instanceof Double number ? (Object) number.longValue() : id);
        } catch (JsonReadException e) {
            // Nobody waits for an answer to a notification.
        }
    }

    private byte[] answer(McpClient client, Session session, Messages.Request request, EventStream events)
            throws InterruptedException {
        try {
            if (discovers(request)) {
                return Messages.result(request.id(), session.server.discover(meta(request.params())));
            }
            Method method = Method.named(request.method());
            refuseOutOfOrder(session, method);
            if (method == Method.LISTEN && !request.withoutParams()) {
                return listen(session, request, events);
            }
            ToolCall call = new ToolCall(new ApiClient(options.api, client.token()), session.server.instanceUrl());
            Object result = session.server.answer(method, request.params(), call);
            if (method == Method.INITIALIZE) {
                if (!session.initialize()) {
                    throw new RpcException(RpcException.INTERNAL, "duplicate \"initialize\" received");
                }
                sessions.open(session);
            }
            return Messages.result(request.id(), result);
        } catch (RpcException e) {
            return Messages.error(request.id(), e);
        }
    }

    private static void refuseOutOfOrder(Session session, Method method) throws RpcException {
        if (method == Method.DISCOVER) {
            throw McpServer.notFound(method);
        }
        if (method != Method.INITIALIZE && method != Method.PING && !session.initialized()) {
            throw new RpcException(RpcException.INVALID_REQUEST,
                    "method \"" + method.wire + "\" is invalid during session initialization");
        }
    }

    private record Acknowledged(@JsonProperty("_meta") Map<String, Object> meta, Map<String, Object> notifications) {}

    /**
     * Confirms a subscription and keeps the request open until the client ends it. Nothing is ever sent on it: what this
     * server offers does not change.
     */
    private byte[] listen(Session session, Messages.Request request, EventStream events)
            throws RpcException, InterruptedException {
        Method.Listen in = (Method.Listen) McpServer.read(Method.LISTEN, request.params());
        if (in.notifications() == null) {
            throw new RpcException(RpcException.INVALID_PARAMS, "invalid params: missing required 'notifications' field");
        }
        Map<String, Object> agreed = new LinkedHashMap<>();
        agree(agreed, "toolsListChanged", in.notifications().toolsListChanged());
        agree(agreed, "promptsListChanged", in.notifications().promptsListChanged());
        agree(agreed, "resourcesListChanged", in.notifications().resourcesListChanged());
        Map<String, Object> meta = Map.of(SUBSCRIPTION_KEY, request.id());
        events.message(Messages.notification("notifications/subscriptions/acknowledged",
                new Acknowledged(meta, agreed)));
        Session.Call call = session.call(request.id());
        while (!agreed.isEmpty() && !events.gone() && session.live() && !options.shuttingDown.getAsBoolean()
                && !call.awaitCancelled(WATCH)) {
            // still subscribed
        }
        return Messages.result(request.id(), Map.of("_meta", meta));
    }

    private static void agree(Map<String, Object> agreed, String name, boolean wanted) {
        if (wanted) {
            agreed.put(name, true);
        }
    }
}
