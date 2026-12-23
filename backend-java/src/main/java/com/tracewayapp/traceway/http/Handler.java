package com.tracewayapp.traceway.http;

/**
 * A gin handler or middleware. Middleware calls {@link Ctx#next()} to run the rest of the chain (or returns without
 * calling it, which also runs the rest, as in gin) and {@link Ctx#abort()} to stop it.
 */
@FunctionalInterface
public interface Handler {
    void handle(Ctx c) throws Exception;
}
