package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.models.telemetry.Profile;
import com.tracewayapp.traceway.models.telemetry.ProfileSample;
import com.tracewayapp.traceway.models.telemetry.ProfileStack;
import com.tracewayapp.traceway.repositories.telemetry.ProfileRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

/** No profile format says which trace it belongs to, so the trace columns stay empty. */
@Repository
@ClickHouseStorage
public class ClickHouseProfileRepository implements ProfileRepository {
    private static final InsertStatement STACKS =
            InsertStatement.of("profiling_stacks", "project_id, service_name, stack_hash, stack, last_seen", null);
    private static final InsertStatement SAMPLES = InsertStatement.of("profiling_samples", """
            project_id, profile_id, service_name, type, unit, is_gauge, start_time, end_time, stack_hash, value, labels, \
            server_name, app_version, trace_id, span_id""", Partition.daily("start_time"));
    private static final InsertStatement PROFILES = InsertStatement.of("profiles", """
            id, project_id, recorded_at, duration, service_name, profile_type, unit, is_gauge, sample_count, total_value, \
            server_name, app_version, attributes, storage_key, trace_id, span_id""", Partition.daily("recorded_at"));

    private final ClickHouseInserts clickHouseInserts;

    ClickHouseProfileRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
    }

    @Override
    public void insertStacks(List<ProfileStack> stacks) {
        clickHouseInserts.insert(STACKS, stacks,
                s -> new Object[] {s.projectId(), s.serviceName(), s.stackHash(), s.stack(), s.lastSeen()});
    }

    @Override
    public void insertSamples(List<ProfileSample> samples) {
        clickHouseInserts.insert(SAMPLES, samples, s -> new Object[] {
            s.projectId(), s.profileId(), s.serviceName(), s.type(), s.unit(), s.gauge(), s.start(), s.end(), s.stackHash(),
            s.value(), s.labels(), s.serverName(), s.appVersion(), "", "",
        });
    }

    @Override
    public void insertProfiles(List<Profile> profiles) {
        clickHouseInserts.insert(PROFILES, profiles, p -> new Object[] {
            p.id(), p.projectId(), p.recordedAt(), p.duration().toNanos(), p.serviceName(), p.type(), p.unit(), p.gauge(),
            p.sampleCount(), p.totalValue(), p.serverName(), p.appVersion(), "{}", p.storageKey(), "", "",
        });
    }
}
