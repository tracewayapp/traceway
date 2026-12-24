package com.tracewayapp.traceway.ext;

import com.tracewayapp.traceway.projects.ProjectHooks.LimitExceededException;
import org.jdbi.v3.core.Handle;

/** What a plan includes. It is asked in the transaction that creates one more, so its count cannot be outdated. */
@FunctionalInterface
public interface Limit {
    /**
     * @param id the organization; for a limit on organizations, the user who creates one
     * @throws LimitExceededException to refuse, see {@link #exceeded}
     */
    void check(Handle tx, int id) throws Exception;

    /** Refuses with status 422 and a message for the user. */
    static LimitExceededException exceeded(String message) {
        return new LimitExceededException(message);
    }
}
