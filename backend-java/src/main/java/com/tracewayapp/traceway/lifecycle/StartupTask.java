package com.tracewayapp.traceway.lifecycle;

/** Runs once the databases are migrated and before the server's own work begins. A failure stops the server. */
@FunctionalInterface
public interface StartupTask {
    void run() throws Exception;
}
