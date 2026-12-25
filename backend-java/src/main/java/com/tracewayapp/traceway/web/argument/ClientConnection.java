package com.tracewayapp.traceway.web.argument;

import com.tracewayapp.traceway.web.ApiRequest;

/** The connection of the client, for work that is pointless once nobody waits for it. */
public final class ClientConnection {
    private final ApiRequest request;

    ClientConnection(ApiRequest request) {
        this.request = request;
    }

    /** Whether the client hung up. */
    public boolean isGone() {
        return request.clientGone();
    }
}
