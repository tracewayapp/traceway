package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.projects.ProjectHooks;
import org.jdbi.v3.core.Handle;

/** Lets an embedding application cap the monitors of an organization ({@code CheckLimitHook}). */
@FunctionalInterface
public interface CheckLimit {
    /** Throws {@link ProjectHooks.LimitExceededException} with the message to show. */
    void check(Handle tx, int organizationId) throws Exception;

    /** The installed limit; without one there is none. */
    final class Hook {
        private static volatile CheckLimit limit = (tx, organizationId) -> { };

        private Hook() {}

        public static void install(CheckLimit check) {
            limit = check;
        }

        public static CheckLimit get() {
            return limit;
        }
    }
}
