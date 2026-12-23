package com.tracewayapp.traceway.mcp.api;

import java.io.IOException;

/** Carries one request of a tool to the HTTP API. */
@FunctionalInterface
public interface ApiTransport {
    /** @param body null for a request without one */
    record Request(String method, String path, String bearer, byte[] body) {}

    record Response(int status, byte[] body) {}

    /** @throws IOException the API could not be reached or did not answer in time */
    Response send(Request request) throws IOException;
}
