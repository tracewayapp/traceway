package com.tracewayapp.traceway.mcp.protocol;

import com.tracewayapp.traceway.http.Ctx;

import java.nio.charset.StandardCharsets;

/** A request turned away with an HTTP status, before any of its messages is handled. */
final class HttpRefusal extends Exception {
    private final int status;
    private final String contentType;
    private final transient byte[] body;

    private HttpRefusal(int status, String contentType, byte[] body) {
        super(null, null, false, false);
        this.status = status;
        this.contentType = contentType;
        this.body = body;
    }

    static HttpRefusal text(int status, String message) {
        return new HttpRefusal(status, "text/plain; charset=utf-8", (message + "\n").getBytes(StandardCharsets.UTF_8));
    }

    /** @param id the refused request's id, null for a notification */
    static HttpRefusal rpc(int status, Object id, RpcException error) {
        return new HttpRefusal(status, "application/json", Messages.error(id, error));
    }

    void write(Ctx c) {
        c.header("Content-Type", contentType);
        if (contentType.startsWith("text/")) {
            c.header("X-Content-Type-Options", "nosniff");
        }
        c.status(status);
        c.write(body);
    }
}
