package com.tracewayapp.traceway.projects;

import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Extension points around project creation that other domains fill in at startup (the Go code calls into the
 * dashboards package directly; here the dashboards module registers itself).
 */
public final class ProjectHooks {
    private ProjectHooks() {}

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

    private static final List<BeforeDelete> BEFORE_DELETE = new CopyOnWriteArrayList<>();

    public static void addBeforeDelete(BeforeDelete hook) {
        BEFORE_DELETE.add(hook);
    }

    public static void runBeforeDelete(Handle tx, java.util.UUID projectId) throws Exception {
        for (BeforeDelete h : BEFORE_DELETE) {
            h.run(tx, projectId);
        }
    }

    private static final List<AfterInsert> AFTER_INSERT = new CopyOnWriteArrayList<>();
    private static final List<PopulateDashboards> POPULATE = new CopyOnWriteArrayList<>();
    private static volatile Limit limit;

    public static void addAfterInsert(AfterInsert hook) {
        AFTER_INSERT.add(hook);
    }

    public static void addPopulateDashboards(PopulateDashboards hook) {
        POPULATE.add(hook);
    }

    public static void setLimit(Limit hook) {
        limit = hook;
    }

    static void runAfterInsert(Handle tx, Project p) {
        for (AfterInsert h : AFTER_INSERT) {
            try {
                h.run(tx, p);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    public static void populateDashboards(Handle tx, Project p, Integer createdBy) throws Exception {
        for (PopulateDashboards h : POPULATE) {
            h.run(tx, p, createdBy);
        }
    }

    public static void checkLimit(Handle tx, int organizationId) throws Exception {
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
