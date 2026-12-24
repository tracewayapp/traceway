package com.tracewayapp.traceway.ops;

import com.tracewayapp.traceway.ops.moveover.ClickHouseLegacyRepository;
import com.tracewayapp.traceway.ops.moveover.LegacyRepository;
import dagger.Binds;

/** The ops side of ClickHouse. */
@dagger.Module
public abstract class ClickHouseOpsBindings {
    private ClickHouseOpsBindings() {}

    @Binds
    abstract LegacyRepository legacyRepository(ClickHouseLegacyRepository implementation);
}
