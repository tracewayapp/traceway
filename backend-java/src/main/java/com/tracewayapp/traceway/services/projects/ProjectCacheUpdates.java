package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.PgListener;
import com.tracewayapp.traceway.db.PgNotify;
import com.tracewayapp.traceway.lifecycle.BackgroundWork;
import com.tracewayapp.traceway.util.Uuids;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Other replicas change projects too: on PostgreSQL, reloads the ones they announce. */
@Component
class ProjectCacheUpdates extends BackgroundWork {
    private final Db db;
    private final PgListener pgListener;
    private final ProjectCache projectCache;
    private Thread listener;

    ProjectCacheUpdates(Db db, PgListener pgListener, ProjectCache projectCache) {
        this.db = db;
        this.pgListener = pgListener;
        this.projectCache = projectCache;
    }

    @Override
    protected void begin() {
        if (db.mainDialect() == Dialect.POSTGRES) {
            listener = pgListener.start(PgNotify.PROJECT_CACHE_CHANNEL, this::changed, projectCache::refresh);
        }
    }

    private void changed(String id) {
        UUID projectId = Uuids.parse(id);
        if (projectId != null) {
            projectCache.reload(projectId);
        }
    }

    @Override
    protected void end() {
        if (listener != null) {
            listener.interrupt();
        }
    }
}
