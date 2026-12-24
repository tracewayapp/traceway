package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.app.StatusDomains;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.monitors.api.StatusPageController;
import com.tracewayapp.traceway.monitors.engine.Synthetics;
import com.tracewayapp.traceway.monitors.engine.SyntheticsHealth;
import com.tracewayapp.traceway.monitors.engine.SyntheticsSettings;
import com.tracewayapp.traceway.monitors.store.CheckIncidentRepository;
import com.tracewayapp.traceway.monitors.store.CheckRunRepository;
import com.tracewayapp.traceway.monitors.store.IncidentUpdateRepository;
import com.tracewayapp.traceway.monitors.store.PostMortemRepository;
import com.tracewayapp.traceway.monitors.store.SqlCheckIncidentRepository;
import com.tracewayapp.traceway.monitors.store.SqlCheckRunRepository;
import com.tracewayapp.traceway.monitors.store.SqlIncidentUpdateRepository;
import com.tracewayapp.traceway.monitors.store.SqlPostMortemRepository;
import com.tracewayapp.traceway.monitors.store.SqlStatusPageRepository;
import com.tracewayapp.traceway.monitors.store.SqlSyntheticCheckRepository;
import com.tracewayapp.traceway.monitors.store.SqlSyntheticRunnerRepository;
import com.tracewayapp.traceway.monitors.store.StatusPageRepository;
import com.tracewayapp.traceway.monitors.store.SyntheticCheckRepository;
import com.tracewayapp.traceway.monitors.store.SyntheticRunnerRepository;
import dagger.Binds;
import dagger.Provides;

/** The repositories of monitors in the main database. */
@dagger.Module
public abstract class MonitorsBindings {
    private MonitorsBindings() {}

    @Binds
    abstract SyntheticCheckRepository syntheticCheckRepository(SqlSyntheticCheckRepository implementation);

    @Binds
    abstract CheckRunRepository checkRunRepository(SqlCheckRunRepository implementation);

    @Binds
    abstract CheckIncidentRepository checkIncidentRepository(SqlCheckIncidentRepository implementation);

    @Binds
    abstract IncidentUpdateRepository incidentUpdateRepository(SqlIncidentUpdateRepository implementation);

    @Binds
    abstract PostMortemRepository postMortemRepository(SqlPostMortemRepository implementation);

    @Binds
    abstract StatusPageRepository statusPageRepository(SqlStatusPageRepository implementation);

    @Binds
    abstract SyntheticRunnerRepository syntheticRunnerRepository(SqlSyntheticRunnerRepository implementation);

    @Binds
    abstract SyntheticsHealth syntheticsHealth(Synthetics implementation);

    @Provides
    static StatusDomains statusDomains(StatusPageController pages) {
        return pages::forHost;
    }

    @Provides
    static SyntheticsSettings settings(Config config) {
        return SyntheticsSettings.of(config);
    }
}
