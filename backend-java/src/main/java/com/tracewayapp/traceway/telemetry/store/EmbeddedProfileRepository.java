package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.telemetry.model.Profile;
import com.tracewayapp.traceway.telemetry.model.ProfileSample;
import com.tracewayapp.traceway.telemetry.model.ProfileStack;

import java.util.List;

/** The profiling tables of the embedded stores. */
final class EmbeddedProfileRepository implements ProfileRepository {
    private static final String UPSERT_STACK = """
            INSERT INTO profiling_stacks (project_id, service_name, stack_hash, stack, last_seen) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (project_id, service_name, stack_hash) DO UPDATE SET last_seen = excluded.last_seen""";

    private final RowWriter writer;

    EmbeddedProfileRepository(RowWriter writer) {
        this.writer = writer;
    }

    @Override
    public void insertStacks(List<ProfileStack> stacks) {
        EmbeddedInserts.run(UPSERT_STACK, stacks, stack -> new Object[] {
            stack.projectId(), stack.serviceName(), stack.stackHash(), Database.stringListValue(stack.stack()), stack.lastSeen()});
    }

    @Override
    public void insertSamples(List<ProfileSample> samples) {
        writer.write(EmbeddedTables.PROFILE_SAMPLES, samples);
    }

    @Override
    public void insertProfiles(List<Profile> profiles) {
        writer.write(EmbeddedTables.PROFILES, profiles);
    }
}
