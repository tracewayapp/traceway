package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.Profile;
import com.tracewayapp.traceway.telemetry.model.ProfileSample;
import com.tracewayapp.traceway.telemetry.model.ProfileStack;

import java.util.List;

/** profiles, profiling_samples and profiling_stacks. */
public interface ProfileRepository {
    static ProfileRepository get() {
        return Repositories.get(ProfileRepository.class);
    }

    /** A stack that is there already is only marked as seen again. */
    void insertStacks(List<ProfileStack> stacks);

    void insertSamples(List<ProfileSample> samples);

    void insertProfiles(List<Profile> profiles);
}
