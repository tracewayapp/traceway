package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.http.Router;

/**
 * One domain of the server; {@link Modules} lists them. Its constructor takes what it routes to and what it runs.
 *
 * <p>Startup calls, for every module in order: {@link #init} (hooks between domains), {@link #migrated}, {@link #start}
 * (background workers, once the first data is there and the caches are loaded), then {@link #routes}. {@link #stop} runs on
 * SIGTERM.
 */
@FunctionalInterface
public interface Module {
    String name();

    /** Hooks this domain into others. No database is migrated yet. */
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
