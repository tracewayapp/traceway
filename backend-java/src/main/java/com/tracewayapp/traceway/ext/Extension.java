package com.tracewayapp.traceway.ext;

/** An application that adds to the server in the same process, such as a hosted offering with plans and billing. */
@FunctionalInterface
public interface Extension {
    /** Runs before anything of the server does: no database is open, and self-monitoring is still off. */
    void extend(Extensions server);
}
