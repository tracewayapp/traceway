package com.tracewayapp.traceway.http;

import com.tracewayapp.traceway.json.GoJson;

/**
 * A 4xx a helper decided on: thrown past the handler and answered as the JSON body it carries. Handlers that use
 * helpers throwing it are registered through {@link #answering}; under {@code Transactional} the 4xx rolls back.
 */
public final class Refusal extends RuntimeException {
    private final int status;
    private final transient Object body;

    /** Answers {@code {"error": message}}. */
    public Refusal(int status, String message) {
        this(status, message, GoJson.error(message));
    }

    public Refusal(int status, String message, Object body) {
        super(message, null, false, false);
        this.status = status;
        this.body = body;
    }

    public int status() {
        return status;
    }

    public static Handler answering(Handler handler) {
        return c -> {
            try {
                handler.handle(c);
            } catch (Refusal r) {
                c.json(r.status, r.body);
            }
        };
    }
}
