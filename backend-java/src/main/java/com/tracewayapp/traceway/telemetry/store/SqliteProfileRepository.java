package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.telemetry.model.Profile;
import com.tracewayapp.traceway.telemetry.model.ProfileSample;
import com.tracewayapp.traceway.telemetry.model.ProfileStack;

import java.util.List;

/** No profile format says which trace it belongs to, so the trace columns stay empty. */
public final class SqliteProfileRepository implements ProfileRepository {
    @Override
    public void insertStacks(List<ProfileStack> stacks) {
        SqliteInserts.run("INSERT OR REPLACE INTO profiling_stacks (project_id, service_name, stack_hash, stack, last_seen)"
                        + " VALUES (?, ?, ?, ?, ?)", stacks,
                stack -> new Object[] {stack.projectId(), stack.serviceName(), stack.stackHash(), GoJson.encodeString(stack.stack()),
                        stack.lastSeen()});
    }

    @Override
    public void insertSamples(List<ProfileSample> samples) {
        SqliteInserts.insert("profiling_samples", "project_id, profile_id, service_name, type, unit, is_gauge, start_time,"
                        + " end_time, stack_hash, value, labels, server_name, app_version, trace_id, span_id", samples,
                sample -> new Object[] {sample.projectId(), sample.profileId(), sample.serviceName(), sample.type(),
                        sample.unit(), sample.gauge(), sample.start(), sample.end(), sample.stackHash(), sample.value(),
                        SqliteInserts.json(sample.labels()), sample.serverName(), sample.appVersion(), "", ""});
    }

    @Override
    public void insertProfiles(List<Profile> profiles) {
        SqliteInserts.insert("profiles", "id, project_id, recorded_at, duration, service_name, profile_type, unit, is_gauge,"
                        + " sample_count, total_value, server_name, app_version, attributes, storage_key, trace_id, span_id", profiles,
                profile -> new Object[] {profile.id(), profile.projectId(), profile.recordedAt(), profile.duration().toNanos(),
                        profile.serviceName(), profile.type(), profile.unit(), profile.gauge(), profile.sampleCount(),
                        profile.totalValue(), profile.serverName(), profile.appVersion(), "{}", profile.storageKey(), "", ""});
    }
}
