package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Profile;
import com.tracewayapp.traceway.models.telemetry.ProfileSample;
import com.tracewayapp.traceway.models.telemetry.ProfileStack;
import java.util.List;

/** profiles, profiling_samples and profiling_stacks. */
public interface ProfileRepository {
    /** A stack that is there already is only marked as seen again. */
    void insertStacks(List<ProfileStack> stacks);

    void insertSamples(List<ProfileSample> samples);

    void insertProfiles(List<Profile> profiles);
}
