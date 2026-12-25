package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.PostgresMigrations;
import com.tracewayapp.traceway.lifecycle.StartupTask;
import com.tracewayapp.traceway.lifecycle.Systemd;
import com.tracewayapp.traceway.services.dashboards.backfill.DashboardBackfills;
import com.tracewayapp.traceway.services.email.EmailService;
import com.tracewayapp.traceway.services.ingest.IngestDrain;
import com.tracewayapp.traceway.services.projects.ProjectCache;
import java.util.List;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * What has to be done before the server listens: migrations, data migrations, the first data and the caches. Background work
 * begins after it.
 */
@Component
class Startup implements SmartLifecycle {
    private final ServerOptions options;
    private final List<PostgresMigrations> applicationMigrations;
    private final List<StartupTask> tasks;
    private final Db db;
    private final DashboardBackfills dashboardBackfills;
    private final Bootstrap bootstrap;
    private final Seed seed;
    private final ProjectCache projectCache;
    private final EmailService email;
    private final IngestDrain ingestDrain;
    private volatile boolean done;

    Startup(ServerOptions options, List<PostgresMigrations> applicationMigrations, List<StartupTask> tasks, Db db,
            DashboardBackfills dashboardBackfills, Bootstrap bootstrap, Seed seed, ProjectCache projectCache,
            EmailService email, IngestDrain ingestDrain) {
        this.options = options;
        this.applicationMigrations = applicationMigrations;
        this.tasks = tasks;
        this.db = db;
        this.dashboardBackfills = dashboardBackfills;
        this.bootstrap = bootstrap;
        this.seed = seed;
        this.projectCache = projectCache;
        this.email = email;
        this.ingestDrain = ingestDrain;
    }

    @Override
    public void start() {
        try {
            run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        done = true;
    }

    private void run() throws Exception {
        if (!options.selfMonitoringToken().isEmpty()) {
            ingestDrain.exempt(options.selfMonitoringToken());
        }
        migrate();
        if (options.seed() == null) {
            bootstrap.run(options.config().server().bootstrapFile());
        } else {
            seed.run(options.seed());
        }
        projectCache.refresh();
        email.announce();
        for (StartupTask task : tasks) {
            task.run();
        }
    }

    private void migrate() throws Exception {
        try (AutoCloseable _ = options.ownsProcess() ? Systemd.extendStartup() : () -> { }) {
            db.migrate(applicationMigrations);
            dashboardBackfills.run();
        }
    }

    @Override
    public void stop() {
        done = false;
    }

    @Override
    public boolean isRunning() {
        return done;
    }

    @Override
    public int getPhase() {
        return 0;
    }
}
