package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.alerting.SloAlertSource;
import dagger.Binds;

/** The objectives, and what the alert rules see of them. */
@dagger.Module
public abstract class SloBindings {
    private SloBindings() {}

    @Binds
    abstract SloRepository sloRepository(SqlSloRepository implementation);

    @Binds
    abstract SloAlertSource sloAlertSource(AlertSource implementation);
}
