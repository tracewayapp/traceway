package com.tracewayapp.traceway.telemetry.read;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.db.Repositories;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** The reads over profiles, profiling_samples and profiling_stacks. */
public interface ProfileReads {
    /** The most values a label is listed with. */
    int MAX_LABEL_VALUES = 1000;

    /** One type of measurement of one service over a time range. */
    record Range(Window window, String service, String type) {}

    /**
     * The samples of a range that are asked for.
     *
     * @param gauge the type measures a moment: it is averaged, never added up over time
     * @param labels the values these labels have to have
     * @param appVersion empty for every version
     * @param serverName empty for every server
     */
    record Selection(Range range, boolean gauge, Map<String, String> labels, String appVersion, String serverName) {}

    /** @param perSecond divides sums by the interval's length */
    record Buckets(long minutes, boolean perSecond) {
        public Buckets {
            minutes = Math.max(1, minutes);
        }

        long seconds() {
            return minutes * 60;
        }
    }

    record Group(String serviceName, String type, String unit, @JsonProperty("isGauge") boolean gauge, long profileCount,
            long sampleCount, long totalValue, Instant lastSeen, List<Double> sparkline) {}

    record Type(String type, String unit, @JsonProperty("isGauge") boolean gauge) {}

    record Series(String key, List<TimePoint> points) {}

    record Dimensions(List<String> appVersions, List<String> serverNames) {}

    /** @param stack root first */
    record StackValue(List<String> stack, long value) {}

    static ProfileReads get() {
        return Repositories.get(ProfileReads.class);
    }

    /** @param search a part of the service's name, whatever its case; empty for every service */
    Page<Group> grouped(Window window, String search, Page.Request page, SortOrder order);

    List<Type> types(Window window, String service);

    List<TimePoint> series(Selection selection, Buckets buckets);

    /**
     * A series for each of the largest values of a dimension.
     *
     * @param dimension {@code app_version}, {@code server_name}, or {@code label:} and a label's name; anything else is an
     *     {@link IllegalArgumentException}
     * @param limit how many series; 0 for the usual number
     */
    List<Series> breakdown(Selection selection, Buckets buckets, String dimension, int limit);

    Dimensions dimensions(Range range);

    /** The values of each label, without the labels that have none. */
    Map<String, List<String>> labels(Range range, List<String> keys);

    /** How much each stack counts, the largest first. Of a gauge, only the last profile of every server does. */
    List<StackValue> stacks(Selection selection);
}
