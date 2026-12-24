package com.tracewayapp.traceway.alerting;

import dagger.Binds;

/** The alerting side of an embedded telemetry store. */
@dagger.Module
public abstract class EmbeddedAlertingBindings {
    private EmbeddedAlertingBindings() {}

    @Binds
    abstract FiredNotificationRepository firedNotificationRepository(EmbeddedFiredNotificationRepository implementation);

    @Binds
    abstract AlertReads alertReads(EmbeddedAlertReads implementation);

    @Binds
    abstract IssueArchive issueArchive(EmbeddedIssueArchive implementation);
}
