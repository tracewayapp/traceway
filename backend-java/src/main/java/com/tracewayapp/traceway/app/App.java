package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.Router;

/** What a module sees of the running server. */
public final class App {
    private final Config config;
    private final Router router;
    private volatile boolean shuttingDown;

    public App(Config config, Router router) {
        this.config = config;
        this.router = router;
    }

    public Config config() {
        return config;
    }

    public Router router() {
        return router;
    }

    public boolean shuttingDown() {
        return shuttingDown;
    }

    void markShuttingDown() {
        shuttingDown = true;
    }
}
