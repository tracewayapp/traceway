package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.telemetry.read.EmbeddedSliReads;
import com.tracewayapp.traceway.telemetry.read.SliReads;
import dagger.Binds;

/** Objectives on an embedded telemetry store. */
@dagger.Module
public abstract class EmbeddedSloBindings {
    private EmbeddedSloBindings() {}

    @Binds
    abstract SloBucketRepository sloBucketRepository(EmbeddedSloBucketRepository implementation);

    @Binds
    abstract SliReads sliReads(EmbeddedSliReads implementation);
}
