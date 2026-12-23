package com.tracewayapp.traceway.telemetry.store;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.Profile;
import com.tracewayapp.traceway.telemetry.model.ProfileSample;
import com.tracewayapp.traceway.telemetry.model.ProfileStack;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** profiles, profiling_samples and profiling_stacks. */
public interface ProfileRepository {
    /** One type of measurement of one service over a time range. */
    record Range(UUID projectId, String service, String type, Instant from, Instant to) {}

    /**
     * The samples of a range that are asked for.
     *
     * @param gauge the type measures a moment: it is averaged, never added up over time
     * @param labels values the sample's labels have to have
     * @param appVersion empty for every version
     * @param serverName empty for every server
     */
    record Selection(Range range, boolean gauge, Map<String, String> labels, String appVersion, String serverName) {}

    /** @param perSecond divides sums by the interval's length */
    record Buckets(int minutes, boolean perSecond) {
        public Buckets {
            minutes = Math.max(1, minutes);
        }

        int seconds() {
            return minutes * 60;
        }
    }

    record Listing(UUID projectId, Instant from, Instant to, String search, String orderBy, boolean ascending, int page,
            int pageSize) {}

    record Group(String serviceName, String type, String unit, @JsonProperty("isGauge") boolean gauge, long profileCount,
            long sampleCount, long totalValue, Instant lastSeen, List<Double> sparkline) {}

    record Groups(List<Group> rows, long total) {}

    record Type(String type, String unit, @JsonProperty("isGauge") boolean gauge) {}

    record Point(Instant timestamp, double value) {}

    record Series(String key, List<Point> points) {}

    /** @param stack root first */
    record StackValue(List<String> stack, long value) {}

    record Dimensions(List<String> appVersions, List<String> serverNames) {}

    static ProfileRepository get() {
        return Repositories.get(ProfileRepository.class);
    }

    /** A stack that is there already is only marked as seen. */
    void insertStacks(List<ProfileStack> stacks);

    void insertSamples(List<ProfileSample> samples);

    void insertProfiles(List<Profile> profiles);

    Groups grouped(Listing listing);

    List<Type> types(UUID projectId, String service, Instant from, Instant to);

    List<Point> series(Selection selection, Buckets buckets);

    /**
     * A series for each of the largest values of a dimension.
     *
     * @param dimension {@code app_version}, {@code server_name} or {@code label:} and a label's name; anything else is an
     *     {@link IllegalArgumentException}
     */
    List<Series> breakdown(Selection selection, Buckets buckets, String dimension, int limit);

    Dimensions dimensions(Range range);

    /** The values of each label, without the labels that have none. */
    Map<String, List<String>> labels(Range range, List<String> keys);

    /** How much each stack counts, the largest first. Of a gauge, only the last profile of every server does. */
    List<StackValue> stacks(Selection selection);
}
