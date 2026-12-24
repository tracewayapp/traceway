package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.projects.ProjectHooks;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

/** Lets an embedding application cap the monitors of an organization ({@code CheckLimitHook}); without one there is no cap. */
@Singleton
public final class CheckLimit {
    @FunctionalInterface
    public interface Check {
        /** Throws {@link ProjectHooks.LimitExceededException} with the message to show. */
        void check(Handle tx, int organizationId) throws Exception;
    }

    private volatile Check limit = (tx, organizationId) -> { };

    @Inject
    CheckLimit() {
}

    public void set(Check check) {
        limit = check;
    }

    public void check(Handle tx, int organizationId) throws Exception {
        limit.check(tx, organizationId);
    }
}
