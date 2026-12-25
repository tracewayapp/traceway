package com.tracewayapp.traceway.db;

/**
 * Whether ClickHouse collects small inserts, unless {@code CH_ASYNC_INSERT} says otherwise. An insert then waits for a flush it
 * shares, so more of them at once cost no parts.
 *
 * @param connections how many inserts may wait at once; never fewer than the server allows itself
 */
public record AsyncInserts(boolean enabled, int connections) {
    public static final AsyncInserts OFF = new AsyncInserts(false, 0);
}
