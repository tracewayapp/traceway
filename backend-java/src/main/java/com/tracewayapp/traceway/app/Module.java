package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.http.Router;

/**
 * One domain of the server. {@link Modules#ALL} lists every module; each owns its own files, so domains are ported
 * in parallel without editing shared registration code.
 *
 * <p>Startup calls, for every module in order: {@link #init} (register repositories for the storage combination,
 * hooks), then {@link #routes}, then (after migrations, the bootstrap file and the project cache)
 * {@link #start} (background workers). {@link #stop} runs on SIGTERM.
 */
public interface Module {
    String name();

    /** Registers repository implementations ({@code Repositories.register}) and cross-domain hooks. */
    default void init(App app) throws Exception {}

    /** Registers routes: {@code api} is the {@code /api} group, {@code root} the origin root. */
    default void routes(App app, Router.Group api, Router.Group root) {}

    /** Runs after the migrations, before the bootstrap file and the caches (Go's startup backfills). */
    default void migrated(App app) throws Exception {}

    /** Starts background workers, once the databases are migrated and the caches loaded. */
    default void start(App app) throws Exception {}

    /** Stops workers on shutdown (bounded; the server stops accepting requests first). */
    default void stop(App app) {}
}
