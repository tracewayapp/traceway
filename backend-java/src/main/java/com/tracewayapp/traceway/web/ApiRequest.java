package com.tracewayapp.traceway.web;

import com.tracewayapp.traceway.util.IpAddresses;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import org.eclipse.jetty.ee11.servlet.ServletContextRequest;
import org.eclipse.jetty.io.SocketChannelEndPoint;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.util.Fields;
import org.springframework.web.util.WebUtils;

/**
 * A request whose body is read through a guard against clients that send without end ({@link RequestBody}).
 *
 * <p>Its parameters are those of the query string alone. A servlet would take a body that calls itself a form for more of
 * them, and {@code curl -d} calls every body a form.
 */
public final class ApiRequest extends HttpServletRequestWrapper {
    private final Request connection;
    private final RequestBody body;
    private final List<Throwable> errors = new ArrayList<>();
    private final long arrived = System.nanoTime();
    private Map<String, String[]> parameters;
    private boolean closing;

    public ApiRequest(HttpServletRequest request) {
        super(request);
        this.connection = ServletContextRequest.getServletContextRequest(request).getRequest();
        this.body = new RequestBody(connection);
    }

    public static ApiRequest of(HttpServletRequest request) {
        ApiRequest found = WebUtils.getNativeRequest(request, ApiRequest.class);
        if (found == null) {
            throw new IllegalStateException("the request did not pass the ApiRequestFilter");
        }
        return found;
    }

    /** A slash separates the parts of a path in its encoded form too, so no variable of a route can hold one. */
    @Override
    public String getRequestURI() {
        String uri = super.getRequestURI();
        return uri.contains("%2") ? uri.replace("%2F", "/").replace("%2f", "/") : uri;
    }

    public RequestBody body() {
        return body;
    }

    /** What went wrong while the request was answered, for the span that records it. */
    public void failed(Throwable error) {
        errors.add(error);
    }

    public List<Throwable> errors() {
        return errors;
    }

    public long elapsedNanos() {
        return System.nanoTime() - arrived;
    }

    /** The first value of a header, {@code ""} when there is none. */
    public String header(String name) {
        String value = getHeader(name);
        return value == null ? "" : value;
    }

    /** The scheme and host the client sent the request to, which a proxy may have forwarded; {@code ""} without a host. */
    public String origin() {
        String scheme = forwarded("X-Forwarded-Proto");
        String host = forwarded("X-Forwarded-Host");
        if (host.isEmpty()) {
            host = header("Host");
        }
        if (host.isEmpty()) {
            return "";
        }
        if (scheme.isEmpty()) {
            scheme = isSecure() ? "https" : "http";
        }
        return scheme + "://" + host;
    }

    /** What the proxy nearest to the client saw. */
    private String forwarded(String name) {
        String[] values = header(name).split(",", 2);
        return values[0].trim();
    }

    /** The address of the peer, without a port; {@code ""} for a request from within the process. */
    public String remoteAddress() {
        return connection.getConnectionMetaData().getRemoteSocketAddress() instanceof InetSocketAddress peer
                && peer.getAddress() != null ? IpAddresses.format(peer.getAddress()) : "";
    }

    /** Gives back what is left of the body once the request is answered. */
    public void close() {
        body.drain(RequestBody.MAX_DRAINED_BYTES);
    }

    /** Whether the connection has to close after the answer, because the rest of the body will not be read. */
    public boolean closing() {
        return closing || body.tooLarge() || !body.drain(RequestBody.MAX_DRAINED_BYTES);
    }

    /**
     * Whether the client closed the connection, for a handler that waits before it does something for the client. Asks
     * the socket, since Jetty only notices while it reads. Call it after the body was read. A byte that arrives now is a
     * pipelined request; it is lost, so the connection closes after this answer and the client sends it again.
     */
    public boolean clientGone() {
        if (!(connection.getConnectionMetaData().getConnection().getEndPoint() instanceof SocketChannelEndPoint endPoint)) {
            return false;
        }
        try {
            int read = endPoint.getChannel().read(ByteBuffer.allocate(1));
            closing |= read > 0;
            return read < 0;
        } catch (IOException e) {
            return true;
        }
    }

    /** Lets the connection be silent for as long as it likes, for a stream or a long poll. */
    public void disableIdleTimeout() {
        connection.getConnectionMetaData().getConnection().getEndPoint().setIdleTimeout(0);
    }

    @Override
    public ServletInputStream getInputStream() {
        InputStream content = body.stream();
        return new ServletInputStream() {
            @Override
            public int read() throws IOException {
                return content.read();
            }

            @Override
            public int read(byte[] into, int offset, int length) throws IOException {
                return content.read(into, offset, length);
            }

            @Override
            public boolean isFinished() {
                return body.ended();
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener listener) {
                throw new UnsupportedOperationException("handlers block");
            }
        };
    }

    @Override
    public BufferedReader getReader() {
        return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }

    @Override
    public Map<String, String[]> getParameterMap() {
        if (parameters == null) {
            Fields query = Request.extractQueryParameters(connection, StandardCharsets.UTF_8);
            parameters = Collections.unmodifiableMap(query.toStringArrayMap());
        }
        return parameters;
    }

    @Override
    public String getParameter(String name) {
        String[] values = getParameterMap().get(name);
        return values == null || values.length == 0 ? null : values[0];
    }

    @Override
    public String[] getParameterValues(String name) {
        return getParameterMap().get(name);
    }

    @Override
    public Enumeration<String> getParameterNames() {
        return Collections.enumeration(getParameterMap().keySet());
    }
}
