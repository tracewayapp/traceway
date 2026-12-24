package com.tracewayapp.traceway.dashboards.backfill;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dashboards.TemplateInstaller;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.projects.ProjectRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/**
 * The data migrations of dashboards. Each runs once per database, in one transaction with the marker that says so, and one
 * instance at a time.
 */
@Singleton
public final class DashboardBackfills {
    private final ProjectRepository projectRepository;
    private final OtelAgentDashboards otelAgentDashboards;
    private final WebPerformanceDashboards webPerformanceDashboards;
    private final Db db;
    private final TemplateInstaller templateInstaller;
    private final WidgetGroups widgetGroups;

    @Inject
    DashboardBackfills(ProjectRepository projectRepository, OtelAgentDashboards otelAgentDashboards,
            WebPerformanceDashboards webPerformanceDashboards, Db db, TemplateInstaller templateInstaller,
            WidgetGroups widgetGroups) {
        this.projectRepository = projectRepository;
        this.otelAgentDashboards = otelAgentDashboards;
        this.webPerformanceDashboards = webPerformanceDashboards;
        this.db = db;
        this.templateInstaller = templateInstaller;
        this.widgetGroups = widgetGroups;
    }

    @FunctionalInterface
    private interface Work {
        int run(Handle tx) throws Exception;
    }

    public void run() throws Exception {
        int converted = once("dashboards backfill", "dashboards", 824737001, widgetGroups::convert);
        if (converted > 0) {
            Log.logf("dashboards backfill: converted %d widget group(s) into dashboards", converted);
        }
        logSources(once("OTel agent dashboard backfill", "otel-agent-dashboard-sources-v2", 824737006,
                otelAgentDashboards::upgradeSources));
        logSources(once("OTel agent dashboard backfill", "otel-agent-filesystem-utilization-v1", 824737006,
                otelAgentDashboards::fixFilesystemSource));
        once("browser defaults migration", "browser-project-default-dashboards-v2.1", 824737008, this::installBrowserDefaults);
        int moved = once("Web Performance dashboard backfill", "browser-performance-dashboard-percentiles", 824737007,
                webPerformanceDashboards::moveToPercentiles);
        if (moved > 0) {
            Log.logf("Backfill: moved %d Web Performance dashboard(s) to percentiles", moved);
        }
    }

    private static void logSources(int updated) {
        if (updated > 0) {
            Log.logf("Backfill: updated the widget sources of %d OTel agent dashboard(s)", updated);
        }
    }

    /** @param title what the error that stops the start names */
    private int once(String title, String name, int lock, Work work) {
        try {
            return once(name, lock, work);
        } catch (Exception e) {
            throw Failed.at(title + " failed", e);
        }
    }

    private int once(String name, int lock, Work work) throws Exception {
        return db.transaction(tx -> {
            if (!db.isSqlite()) {
                tx.execute("SELECT pg_advisory_xact_lock(" + lock + ")");
            }
            int runs = tx.createQuery("SELECT COUNT(*) FROM backfill_runs WHERE name = :name").bind("name", name)
                    .mapTo(Integer.class).one();
            if (runs > 0) {
                return 0;
            }
            int changed = work.run(tx);
            tx.createUpdate("INSERT INTO backfill_runs (name, ran_at) VALUES (:name, :ran_at)").bind("name", name)
                    .bind("ran_at", Instant.now()).execute();
            return changed;
        });
    }

    /** Once applied, deleting a default dashboard stays the user's choice across restarts. */
    private int installBrowserDefaults(Handle tx) throws Exception {
        List<UUID> projects = tx.createQuery("SELECT id FROM projects WHERE organization_id IS NOT NULL ORDER BY organization_id, id")
                .mapTo(UUID.class).list();
        for (UUID id : projects) {
            templateInstaller.ensureBrowserDefault(tx, projectRepository.findById(tx, id).orElseThrow());
        }
        return projects.size();
    }
}
