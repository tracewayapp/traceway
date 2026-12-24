package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.ingest.IngestDrain;
import com.tracewayapp.traceway.ingest.IngestSlots;
import com.tracewayapp.traceway.ingest.client.ClientMetrics;
import com.tracewayapp.traceway.projects.ProjectCache;
import com.tracewayapp.traceway.storage.ObjectStore;
import dagger.BindsInstance;

/** The parts of the server that starting and stopping it need. Dagger builds them, and through them everything else. */
interface ServerComponent extends ExtensionPoints {
    Modules modules();

    Bootstrap bootstrap();

    Seed seed();

    ProjectCache projectCache();

    IngestDrain ingestDrain();

    ClientMetrics clientMetrics();

    static ServerComponent of(Config config, Db db, ObjectStore store, IngestSlots slots) {
        Factory factory = config.storage == Storage.PGCH ? DaggerClickHouseServer.factory() : DaggerEmbeddedServer.factory();
        return factory.create(config, db, store, slots);
    }

    interface Factory {
        ServerComponent create(@BindsInstance Config config, @BindsInstance Db db, @BindsInstance ObjectStore store,
                               @BindsInstance IngestSlots slots);
    }
}
