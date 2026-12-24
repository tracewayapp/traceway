package com.tracewayapp.traceway.mcp.protocol;

import com.tracewayapp.traceway.agentauth.Issuer;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.IpAddresses;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.mcp.api.ApiClient;
import com.tracewayapp.traceway.mcp.api.ApiTransport;
import com.tracewayapp.traceway.mcp.catalog.Catalog;
import com.tracewayapp.traceway.mcp.json.JsonReadException;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.mcp.json.SegmentJson;
import com.tracewayapp.traceway.mcp.tools.ToolCall;
import com.tracewayapp.traceway.util.GoQuote;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MCP's Streamable HTTP transport with sessions, as Go's MCP SDK serves it: POST brings messages and streams their
 * answers as events, GET holds a stream open for messages of the server (which has none to send), DELETE ends a session.
 */
public final class StreamableHttp implements Handler {
    /** @param shuttingDown ends the streams that would hold the server up */
    public record Options(boolean write, ApiTransport api, Duration idleTimeout, Duration keepAlive, BooleanSupplier shuttingDown) {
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

    private final Issuer issuer;
    private final Options options;
    private final Sessions sessions = new Sessions();

    public StreamableHttp(Issuer issuer, Options options) {
        this.issuer = issuer;
        this.options = options;
    }

    @Override
    public void handle(Ctx c) throws IOException, InterruptedException {
        try {
            refuseForeignHost(c);
            switch (c.method()) {
                case "GET" -> get(c);
                case "DELETE" -> delete(c);
                default -> post(c);
            }
        } catch (HttpRefusal refusal) {
            refusal.write(c);
        }
    }

    // ---- what every request has to bring -----------------------------------------------------------------------

    /** A browser page that rebinds its name to this machine sends its own name as the host. */
    private static void refuseForeignHost(Ctx c) throws HttpRefusal {
        if (loopback(c.remoteIP()) && !loopback(withoutPort(c.host()))) {
            throw HttpRefusal.text(403, "Forbidden: invalid Host header " + GoQuote.quote(c.host()));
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

    private static boolean accepts(Ctx c, String type, String wildcard) {
        for (String value : c.headerValues("Accept")) {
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

    private static boolean acceptsEvents(Ctx c) {
        return accepts(c, "text/event-stream", "text/*");
    }

    private Session session(Ctx c) throws HttpRefusal {
        String id = c.header(SESSION);
        if (id.isEmpty()) {
            throw HttpRefusal.text(400, "Bad Request: " + c.method() + " requires an " + SESSION + " header");
        }
        Session session = sessions.find(id);
        if (session == null) {
            throw HttpRefusal.text(404, "session not found");
        }
        if (session.userId != userId(c)) {
            throw HttpRefusal.text(403, "session user mismatch");
        }
        refuseUnknownVersion(c);
        return session;
    }

    private static int userId(Ctx c) {
        return c.<Integer>get(AuthContext.USER_ID);
    }

    /** A revision later than those known passes here and is refused per request, in a way its clients understand. */
    private static void refuseUnknownVersion(Ctx c) throws HttpRefusal {
        String version = c.header(VERSION);
        if (!version.isEmpty() && !Versions.KNOWN.contains(version) && !Versions.from(version, Versions.STATELESS)) {
            throw HttpRefusal.text(400, "Bad Request: Unsupported protocol version (supported versions: "
                    + String.join(",", Versions.KNOWN) + ")");
        }
    }

    // ---- GET and DELETE -----------------------------------------------------------------------------------------

    private void get(Ctx c) throws HttpRefusal, IOException, InterruptedException {
        if (!acceptsEvents(c)) {
            throw HttpRefusal.text(400, "Accept must contain 'text/event-stream' for GET requests");
        }
        Session session = session(c);
        refuseReplay(c);
        if (!session.openStream()) {
            throw HttpRefusal.text(409, "stream ID conflicts with ongoing stream");
        }
        try {
            EventStream.headers(c);
            c.disableIdleTimeout();
            OutputStream out = c.stream();
            out.write(": ok\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            while (session.live() && !c.clientGone() && !options.shuttingDown.getAsBoolean()) {
                Thread.sleep(WATCH);
            }
        } finally {
            session.closeStream();
        }
    }

    /** Streams are not recorded, so there is nothing to resume. */
    private static void refuseReplay(Ctx c) throws HttpRefusal {
        if (c.headerValues(LAST_EVENT).isEmpty()) {
            return;
        }
        String id = c.header(LAST_EVENT);
        throw HttpRefusal.text(400, id.matches("[^_]*_\\+?[0-9]{1,18}") ? "stream replay unsupported"
                : "malformed Last-Event-ID " + GoQuote.quote(id));
    }

    private void delete(Ctx c) throws HttpRefusal {
        sessions.close(session(c));
        c.abortWithStatus(204);
    }

    // ---- POST ---------------------------------------------------------------------------------------------------

    private void post(Ctx c) throws HttpRefusal, IOException, InterruptedException {
        if (!isJson(c.header("Content-Type"))) {
            throw HttpRefusal.text(415, "Content-Type must be 'application/json'");
        }
        if (!accepts(c, "application/json", "application/*") || !acceptsEvents(c)) {
            throw HttpRefusal.text(400, "Accept must contain both 'application/json' and 'text/event-stream'");
        }
        if (!c.header(SESSION).isEmpty()) {
            Session session = session(c);
            session.startPost();
            try {
                post(c, session);
            } finally {
                session.endPost();
            }
            return;
        }
        refuseUnknownVersion(c);
        String instanceUrl = issuer.baseUrl(c);
        McpServer server = new McpServer(Catalog.of(options.write, CloudInstance.matches(instanceUrl)), instanceUrl);
        post(c, new Session(Sessions.newId(), userId(c), server, options.idleTimeout));
    }

    private void post(Ctx c, Session session) throws HttpRefusal, InterruptedException {
        List<Messages.Request> requests = requests(c);
        requests.stream().filter(request -> !request.call()).forEach(request -> notified(session, request));
        Map<Object, Messages.Request> calls = new LinkedHashMap<>();
        requests.stream().filter(Messages.Request::call).forEach(request -> calls.put(request.id(), request));
        if (calls.isEmpty()) {
            c.abortWithStatus(202);
            return;
        }
        EventStream.headers(c);
        for (Messages.Request call : calls.values()) {
            refuseUndiscoverable(session, call);
        }
        c.header("X-Accel-Buffering", "no");
        if (requests.stream().anyMatch(request -> request.method().equals(Method.INITIALIZE.wire))) {
            c.header(SESSION, session.id);
        }
        Object repeated = session.begin(calls.keySet());
        if (repeated != null) {
            throw HttpRefusal.rpc(400, repeated,
                    new RpcException(RpcException.INVALID_REQUEST, "duplicate in-flight request ID " + repeated));
        }
        c.disableIdleTimeout();
        try (EventStream events = new EventStream(c, options.keepAlive)) {
            for (Messages.Request call : calls.values()) {
                events.message(answer(c, session, call, events));
                session.end(call.id());
            }
        } finally {
            calls.keySet().forEach(session::end);
        }
    }

    /** The messages of the body, all of which this transport can take. */
    private static List<Messages.Request> requests(Ctx c) throws HttpRefusal {
        if (!c.headerValues(LAST_EVENT).isEmpty()) {
            throw HttpRefusal.text(400, "can't send Last-Event-ID for POST request");
        }
        Messages.Body body;
        try {
            body = Messages.read(body(c));
        } catch (Messages.MalformedException e) {
            throw HttpRefusal.text(400, "malformed payload: " + e.getMessage());
        }
        String version = c.header(VERSION).isEmpty() ? Versions.UNSPECIFIED : c.header(VERSION);
        if (body.batch() && Versions.from(version, Versions.WITHOUT_BATCHES)) {
            throw HttpRefusal.text(400, "JSON-RPC batching is not supported in " + Versions.WITHOUT_BATCHES
                    + " and later (request version: " + version + ")");
        }
        List<Messages.Request> requests = body.messages().stream()
                .filter(Messages.Request.class::isInstance).map(Messages.Request.class::cast).toList();
        for (Messages.Request request : requests) {
            refuseUnfit(request, version);
            refuseStateless(c, request, version);
        }
        if (!body.batch() && requests.size() == 1) {
            refuseMisnamed(c, requests.getFirst());
        }
        return requests;
    }

    private static byte[] body(Ctx c) throws HttpRefusal {
        c.limitBody(MAX_BODY);
        byte[] body;
        try {
            body = c.body();
        } catch (IOException e) {
            throw c.requestBody().tooLarge() ? HttpRefusal.text(413, "request body exceeds " + MAX_BODY + " bytes")
                    : HttpRefusal.text(400, "failed to read body");
        }
        if (body.length == 0) {
            throw HttpRefusal.text(400, "POST requires a non-empty body");
        }
        return body;
    }

    private static void refuseUnfit(Messages.Request request, String version) throws HttpRefusal {
        String name = GoQuote.quote(request.method());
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
    private static void refuseStateless(Ctx c, Messages.Request request, String version) throws HttpRefusal {
        String named = namedVersion(request.params());
        if (named.isEmpty() && !(request.call() && Versions.from(version, Versions.STATELESS))) {
            return;
        }
        if (!request.method().equals(Method.DISCOVER.wire)) {
            throw HttpRefusal.rpc(400, request.id(), new RpcException(RpcException.UNSUPPORTED_VERSION,
                    "protocol version " + GoQuote.quote(version) + " is not supported by this server",
                    new RpcException.VersionData(Versions.SERVED, version)));
        }
        String header = c.header(VERSION);
        if (header.isEmpty()) {
            throw mismatch(request, VERSION + " header is required for requests carrying \"" + Versions.META_KEY + "\"");
        }
        if (named.isEmpty()) {
            throw HttpRefusal.rpc(400, request.id(),
                    new RpcException(RpcException.INVALID_PARAMS, "missing or invalid _meta field \"" + Versions.META_KEY + "\""));
        }
        if (!header.equals(named)) {
            throw mismatch(request, VERSION + " header " + GoQuote.quote(header) + " does not match request "
                    + Versions.META_KEY + " " + GoQuote.quote(named));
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

    private static void refuseMisnamed(Ctx c, Messages.Request request) throws HttpRefusal {
        if (!Versions.from(c.header(VERSION), Versions.STATELESS)) {
            return;
        }
        String named = c.header("Mcp-Method");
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

    private byte[] answer(Ctx c, Session session, Messages.Request request, EventStream events) throws InterruptedException {
        try {
            if (discovers(request)) {
                return Messages.result(request.id(), session.server.discover(meta(request.params())));
            }
            Method method = Method.named(request.method());
            refuseOutOfOrder(session, method);
            if (method == Method.LISTEN && !request.withoutParams()) {
                return listen(session, request, events);
            }
            ToolCall call = new ToolCall(new ApiClient(options.api, bearer(c)), session.server.instanceUrl());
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

    /** The token of this request rather than of the one that opened the session: clients renew it in between. */
    private static String bearer(Ctx c) {
        return c.header("Authorization").trim().split("\\s+")[1];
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

    /**
     * Confirms a subscription and keeps the request open until the client ends it. Nothing is ever sent on it: what this
     * server offers does not change.
     */
    private byte[] listen(Session session, Messages.Request request, EventStream events) throws RpcException, InterruptedException {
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
                GoJson.h("_meta", meta, "notifications", agreed)));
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
