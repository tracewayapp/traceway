package com.tracewayapp.traceway.monitors.api;

import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.json.GoJson;

/** Ends a handler with a client error: {@code {"error": message}} under the status. A transaction is rolled back. */
public final class Refusal extends RuntimeException {
    private final int status;

    Refusal(int status, String message) {
        super(message, null, false, false);
        this.status = status;
    }

    static Refusal badRequest(String message) {
        return new Refusal(400, message);
    }

    static Refusal notFound(String message) {
        return new Refusal(404, message);
    }

    static Refusal invalid(String message) {
        return new Refusal(422, message);
    }

    /** The handler with its refusals turned into answers. */
    public static Handler answered(Handler handler) {
        return c -> {
            try {
                handler.handle(c);
            } catch (Refusal r) {
                c.json(r.status, GoJson.error(r.getMessage()));
            }
        };
    }
}
