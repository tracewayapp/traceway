package com.tracewayapp.traceway.middleware;

import com.tracewayapp.traceway.http.Handler;

/** {@code cors.middleware.go}: fixed CORS answers; an OPTIONS preflight ends with 204. */
public final class Cors {
    private Cors() {}

    static final String MCP_ALLOW_HEADERS = "Authorization, Content-Type, Accept, Mcp-Session-Id, Mcp-Protocol-Version, Last-Event-ID";
    static final String REPORT_ALLOW_HEADERS = "Content-Type, Content-Encoding, Authorization";

    public static final Handler CORS_REPORT = cors("POST, OPTIONS", REPORT_ALLOW_HEADERS, "Retry-After", "7200");
    public static final Handler OPAMP_CORS = cors("POST, OPTIONS", REPORT_ALLOW_HEADERS + ", OpAMP-Instance-UID", "Retry-After", "7200");
    public static final Handler MCP_CORS = cors("GET, POST, DELETE, OPTIONS", MCP_ALLOW_HEADERS, "Mcp-Session-Id, WWW-Authenticate", "600");
    public static final Handler WELL_KNOWN_CORS = cors("GET, OPTIONS", MCP_ALLOW_HEADERS, "", "600");
    public static final Handler OAUTH_CORS = cors("POST, OPTIONS", MCP_ALLOW_HEADERS, "", "600");

    static Handler cors(String methods, String headers, String expose, String maxAge) {
        return c -> {
            c.header("Access-Control-Allow-Origin", "*");
            c.header("Access-Control-Allow-Methods", methods);
            c.header("Access-Control-Allow-Headers", headers);
            if (!expose.isEmpty()) {
                c.header("Access-Control-Expose-Headers", expose);
            }
            if (!maxAge.isEmpty()) {
                c.header("Access-Control-Max-Age", maxAge);
            }
            if (c.method().equals("OPTIONS")) {
                c.abortWithStatus(204);
                return;
            }
            c.next();
        };
    }
}
