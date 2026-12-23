package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.json.GoJson;

/**
 * A route whose handler is not ported yet. The route and its middleware chain are registered exactly as in Go, so
 * authentication and access checks already behave; only a request that passes them gets this 501.
 */
public final class Stub {
    private Stub() {}

    public static Handler todo(String goHandler) {
        return c -> c.json(501, GoJson.error("not implemented in the Java server yet: " + goHandler));
    }

    /** A middleware not ported yet that lets the request through (ingest admission, prefetch, gzip). */
    public static Handler passThrough(String goMiddleware) {
        return c -> c.next();
    }

    /** A credential check not ported yet: refuses every request, so nothing is exposed by accident. */
    public static Handler deny(String goMiddleware) {
        return c -> c.abortWithStatus(401);
    }
}
