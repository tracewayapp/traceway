package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import dagger.Binds;
import dagger.Provides;

/** The alerting side of ClickHouse. */
@dagger.Module
public abstract class ClickHouseAlertingBindings {
    private ClickHouseAlertingBindings() {}

    @Binds
    abstract FiredNotificationRepository firedNotificationRepository(ClickHouseFiredNotificationRepository implementation);

    @Binds
    abstract AlertReads alertReads(ClickHouseAlertReads implementation);

    @Provides
    static IssueArchive issueArchive(ExceptionReads exceptions) {
        return exceptions::archive;
    }
}
