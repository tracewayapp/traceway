package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import com.tracewayapp.traceway.telemetry.store.RowWriter;

/** Registers the telemetry repositories of the alerting domain. */
public final class AlertStores {
    private AlertStores() {}

    public static void register(Storage storage) {
        Repositories.register(FiredNotificationRepository.class, new EmbeddedFiredNotificationRepository(RowWriter.of(storage)));
        Repositories.register(AlertReads.class, new EmbeddedAlertReads(EmbeddedDialect.of(storage)));
        Repositories.register(IssueArchive.class, new EmbeddedIssueArchive());
    }
}
