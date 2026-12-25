package com.tracewayapp.traceway.mcp.protocol;

import com.tracewayapp.traceway.web.ApiRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;

/** A request turned away with an HTTP status, before any of its messages is handled. */
public final class HttpRefusal extends Exception {
    private final int status;
    private final String contentType;
    private final transient byte[] body;
    private final String challenge;

    private HttpRefusal(int status, String contentType, byte[] body, String challenge) {
        super(null, null, false, false);
        this.status = status;
        this.contentType = contentType;
        this.body = body;
        this.challenge = challenge;
    }

    public static HttpRefusal text(int status, String message) {
        return challenge(status, message, "");
    }

    /** @param challenge how to authenticate, for the {@code WWW-Authenticate} header */
    public static HttpRefusal challenge(int status, String message, String challenge) {
        return new HttpRefusal(status, "text/plain; charset=utf-8", (message + "\n").getBytes(StandardCharsets.UTF_8), challenge);
    }

    /** @param id the refused request's id, null for a notification */
    static HttpRefusal rpc(int status, @Nullable Object id, RpcException error) {
        return new HttpRefusal(status, "application/json", Messages.error(id, error), "");
    }

    public void write(ApiRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(status);
        response.setContentType(contentType);
        if (contentType.startsWith("text/")) {
            response.setHeader("X-Content-Type-Options", "nosniff");
        }
        if (!challenge.isEmpty()) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, challenge);
        }
        if (request.closing()) {
            response.setHeader(HttpHeaders.CONNECTION, "close");
        }
        response.getOutputStream().write(body);
    }
}
