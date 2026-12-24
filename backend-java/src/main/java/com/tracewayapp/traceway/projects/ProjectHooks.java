package com.tracewayapp.traceway.projects;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Extension points around project creation that other domains fill in at startup (the Go code calls into the
 * dashboards package directly; here the dashboards module registers itself).
 */
@Singleton
public final class ProjectHooks {
    /** Runs inside {@code createWithOrganization}, after the insert ({@code dashboards.EnsureBrowserDefault}). */
    public interface AfterInsert {
        void run(Handle tx, Project project) throws Exception;
    }

    /** {@code PopulateDashboardsOnCreate(tx, project, createdBy)}: called by the create endpoints. */
    public interface PopulateDashboards {
        void run(Handle tx, Project project, Integer createdBy) throws Exception;
    }

    /** {@code ProjectLimitHook}: throws {@link LimitExceededException} to refuse a new project (cloud plans). */
    public interface Limit {
        void check(Handle tx, int organizationId) throws Exception;
    }

    /** Runs inside the delete transaction before the rows go ({@code outbox.CancelForProject}). */
    public interface BeforeDelete {
        void run(Handle tx, java.util.UUID projectId) throws Exception;
    }

    private final List<BeforeDelete> beforeDelete = new CopyOnWriteArrayList<>();

    public void addBeforeDelete(BeforeDelete hook) {
        beforeDelete.add(hook);
    }

    public void runBeforeDelete(Handle tx, java.util.UUID projectId) throws Exception {
        for (BeforeDelete h : beforeDelete) {
            h.run(tx, projectId);
        }
    }

    private final List<AfterInsert> afterInsert = new CopyOnWriteArrayList<>();
    private final List<PopulateDashboards> populate = new CopyOnWriteArrayList<>();
    private volatile Limit limit;

    @Inject
    ProjectHooks() {
}

    public void addAfterInsert(AfterInsert hook) {
        afterInsert.add(hook);
    }

    public void addPopulateDashboards(PopulateDashboards hook) {
        populate.add(hook);
    }

    public void setLimit(Limit hook) {
        limit = hook;
    }

    void runAfterInsert(Handle tx, Project p) {
        for (AfterInsert h : afterInsert) {
            try {
                h.run(tx, p);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    public void populateDashboards(Handle tx, Project p, Integer createdBy) throws Exception {
        for (PopulateDashboards h : populate) {
            h.run(tx, p, createdBy);
        }
    }

    public void checkLimit(Handle tx, int organizationId) throws Exception {
        Limit l = limit;
        if (l != null) {
            l.check(tx, organizationId);
        }
    }

    /** {@code LimitExceededError}: answered 422 with its message. */
    public static final class LimitExceededException extends Exception {
        public LimitExceededException(String message) {
            super(message);
        }
    }
}
