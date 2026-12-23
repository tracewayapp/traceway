package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.oncall.OncallModels.Page;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

public interface PageRepository {
    static PageRepository get() {
        return Repositories.get(PageRepository.class);
    }

    Optional<Page> findById(Handle tx, int id);

    Optional<Page> findUnresolvedByDedupKey(Handle tx, String dedupKey);

    void bumpEvent(Handle tx, int id, Instant now);

    /** The page only while it is still due: skips one acknowledged, resolved or claimed since the due list was read. */
    Optional<Page> findDueById(Handle tx, int id, Instant now);

    List<Page> findDue(Handle tx, Instant now);

    /** New-error and regression pages carry the hash after the {@code ruleId|} prefix, so the suffix match is exact. */
    List<Page> findUnresolvedByIssueHash(Handle tx, UUID projectId, String hash);

    List<Page> findByProject(Handle tx, UUID projectId, String status, int limit, long offset);

    int countByProject(Handle tx, UUID projectId, String status);

    /** @param status {@code open}, {@code acknowledged}, {@code resolved}, {@code active} or anything else for all */
    List<Page> findByOrganization(Handle tx, int organizationId, String status, String search, Instant from,
                                         Instant to, int limit, long offset);

    int countByOrganization(Handle tx, int organizationId, String status, String search, Instant from, Instant to);

    int create(Handle tx, Page page);

    /**
     * Advances the escalation clock. False when the page is no longer open; the caller must then roll the claim back,
     * because the deliveries it inserted were invisible to the acknowledge's cancel.
     */
    boolean updateEscalationState(Handle tx, int id, int level, int iteration, Instant nextEscalationAt, Instant now);

    /** open to acknowledged; false when the page was not open. {@code userId} null is an anonymous link. */
    boolean acknowledge(Handle tx, int id, Integer userId, String via, Instant now);

    /** open or acknowledged to resolved; false when already resolved. {@code userId} null is the system. */
    boolean resolve(Handle tx, int id, Integer userId, Instant now);
}
