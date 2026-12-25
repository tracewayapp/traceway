package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.models.telemetry.Profile;
import com.tracewayapp.traceway.models.telemetry.ProfileSample;
import com.tracewayapp.traceway.models.telemetry.ProfileStack;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.ProfileRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

/** The profiling tables of the embedded stores. */
@Repository
@EmbeddedStorage
public class EmbeddedProfileRepository implements ProfileRepository {
    /** No profile format says which trace it belongs to, so the trace columns stay empty. */
    private static final TableRows<ProfileSample> PROFILE_SAMPLES = new TableRows<>("profiling_samples", """
            project_id, profile_id, service_name, type, unit, is_gauge, start_time, end_time, stack_hash, value, labels, \
            server_name, app_version, trace_id, span_id""", s -> new Object[] {
                s.projectId(), s.profileId(), s.serviceName(), s.type(), s.unit(), s.gauge(), s.start(), s.end(),
                s.stackHash(), s.value(), AttributeText.json(s.labels()), s.serverName(), s.appVersion(), "", ""});

    private static final TableRows<Profile> PROFILES = new TableRows<>("profiles", """
            id, project_id, recorded_at, duration, service_name, profile_type, unit, is_gauge, sample_count, total_value, \
            server_name, app_version, attributes, storage_key, trace_id, span_id""", p -> new Object[] {
                p.id(), p.projectId(), p.recordedAt(), p.duration().toNanos(), p.serviceName(), p.type(), p.unit(), p.gauge(),
                p.sampleCount(), p.totalValue(), p.serverName(), p.appVersion(), "{}", p.storageKey(), "", ""});

    private static final String UPSERT_STACK = """
            INSERT INTO profiling_stacks (project_id, service_name, stack_hash, stack, last_seen) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (project_id, service_name, stack_hash) DO UPDATE SET last_seen = excluded.last_seen""";

    private final EmbeddedInserts embeddedInserts;
    private final RowWriter writer;

    EmbeddedProfileRepository(EmbeddedInserts embeddedInserts, RowWriter writer) {
        this.embeddedInserts = embeddedInserts;
        this.writer = writer;
    }

    @Override
    public void insertStacks(List<ProfileStack> stacks) {
        embeddedInserts.run(UPSERT_STACK, stacks, stack -> new Object[] {
                stack.projectId(), stack.serviceName(), stack.stackHash(), Database.stringListValue(stack.stack()),
                stack.lastSeen()});
    }

    @Override
    public void insertSamples(List<ProfileSample> samples) {
        writer.write(PROFILE_SAMPLES, samples);
    }

    @Override
    public void insertProfiles(List<Profile> profiles) {
        writer.write(PROFILES, profiles);
    }
}
