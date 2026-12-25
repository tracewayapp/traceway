package com.tracewayapp.traceway.services.notifications;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/** Closes a {@link TestServer}'s databases before JUnit deletes their directory: an open pool can still write a file there. */
public final class ClosesDatabases implements AfterEachCallback {
    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        for (TestServer server : TestServer.OPEN) {
            server.close();
        }
        TestServer.OPEN.clear();
    }
}
