package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.telemetry.read.ClickHouseSliReads;
import com.tracewayapp.traceway.telemetry.read.SliReads;
import dagger.Binds;

/** Objectives on ClickHouse. */
@dagger.Module
public abstract class ClickHouseSloBindings {
    private ClickHouseSloBindings() {}

    @Binds
    abstract SloBucketRepository sloBucketRepository(ClickHouseSloBucketRepository implementation);

    @Binds
    abstract SliReads sliReads(ClickHouseSliReads implementation);
}
