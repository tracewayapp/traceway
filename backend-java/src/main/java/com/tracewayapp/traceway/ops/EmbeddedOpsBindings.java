package com.tracewayapp.traceway.ops;

import com.tracewayapp.traceway.ops.moveover.EmbeddedLegacyRepository;
import com.tracewayapp.traceway.ops.moveover.LegacyRepository;
import dagger.Binds;

/** The ops side of an embedded telemetry store. */
@dagger.Module
public abstract class EmbeddedOpsBindings {
    private EmbeddedOpsBindings() {}

    @Binds
    abstract LegacyRepository legacyRepository(EmbeddedLegacyRepository implementation);
}
