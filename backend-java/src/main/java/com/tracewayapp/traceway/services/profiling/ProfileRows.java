package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.models.telemetry.Profile;
import com.tracewayapp.traceway.models.telemetry.ProfileSample;
import com.tracewayapp.traceway.models.telemetry.ProfileStack;
import com.tracewayapp.traceway.repositories.telemetry.ProfileRepository;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The rows of an upload: each type of measurement in a profile is a row, and so is each of its samples. */
record ProfileRows(List<ProfileStack> stacks, List<ProfileSample> samples, List<Profile> profiles) {
    static ProfileRows of(UUID projectId, List<DecodedProfile> decoded) {
        ProfileRows rows = new ProfileRows(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        decoded.forEach(profile -> rows.add(projectId, profile));
        return rows;
    }

    private void add(UUID projectId, DecodedProfile decoded) {
        DecodedProfile.Meta meta = decoded.meta();
        for (CallStack stack : decoded.stacks()) {
            stacks.add(new ProfileStack(projectId, meta.service(), stack.hash(), stack.frames(), meta.end()));
        }
        Map<DecodedProfile.SampleType, List<DecodedProfile.Sample>> byType = new LinkedHashMap<>();
        decoded.samples().forEach(sample -> byType.computeIfAbsent(sample.type(), type -> new ArrayList<>()).add(sample));
        byType.forEach((type, counted) -> {
            UUID id = UUID.randomUUID();
            boolean gauge = type.isGauge();
            long total = 0;
            for (DecodedProfile.Sample sample : counted) {
                total += sample.value();
                samples.add(new ProfileSample(projectId, id, meta.service(), type.name(), type.unit(), gauge, meta.start(),
                        meta.end(), sample.stackHash(), sample.value(), sample.labels(), meta.serverName(), meta.appVersion()));
            }
            profiles.add(new Profile(id, projectId, meta.start(), Duration.between(meta.start(), meta.end()), meta.service(),
                    type.name(), type.unit(), gauge, counted.size(), total, meta.serverName(), meta.appVersion(), ""));
        });
    }

    ProfileRows archivedAs(String storageKey) {
        return new ProfileRows(stacks, samples, profiles.stream().map(profile -> profile.withStorageKey(storageKey)).toList());
    }

    /** Stacks go first, so no sample is ever stored before the stack it points at. */
    void store(ProfileRepository repository) {
        repository.insertStacks(stacks);
        repository.insertSamples(samples);
        repository.insertProfiles(profiles);
    }
}
