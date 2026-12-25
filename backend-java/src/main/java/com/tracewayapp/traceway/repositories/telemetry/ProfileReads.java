package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.ProfileDimensions;
import com.tracewayapp.traceway.models.telemetry.ProfileGroup;
import com.tracewayapp.traceway.models.telemetry.ProfileSeries;
import com.tracewayapp.traceway.models.telemetry.ProfileType;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.ProfileFilter;
import com.tracewayapp.traceway.models.telemetry.search.ProfileRange;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.util.List;
import java.util.Map;

/** The reads over profiles, profiling_samples and profiling_stacks. */
public interface ProfileReads {
    /** The most values a label is listed with. */
    int MAX_LABEL_VALUES = 1000;

    /** @param perSecond divides sums by the interval's length */
    record Buckets(long minutes, boolean perSecond) {
        public Buckets {
            minutes = Math.max(1, minutes);
        }

        public long seconds() {
            return minutes * 60;
        }
    }

    /** @param stack root first */
    record StackValue(List<String> stack, long value) {}

    /** @param search a part of the service's name, whatever its case; empty for every service */
    Page<ProfileGroup> grouped(Window window, String search, Page.Request page, SortOrder order);

    List<ProfileType> types(Window window, String service);

    List<TimePoint> series(ProfileFilter selection, Buckets buckets);

    /**
     * A series for each of the largest values of a dimension.
     *
     * @param dimension {@code app_version}, {@code server_name}, or {@code label:} and a label's name; anything else is an
     *     {@link IllegalArgumentException}
     * @param limit how many series; 0 for the usual number
     */
    List<ProfileSeries> breakdown(ProfileFilter selection, Buckets buckets, String dimension, int limit);

    ProfileDimensions dimensions(ProfileRange range);

    /** The values of each label, without the labels that have none. */
    Map<String, List<String>> labels(ProfileRange range, List<String> keys);

    /** How much each stack counts, the largest first. Of a gauge, only the last profile of every server does. */
    List<StackValue> stacks(ProfileFilter selection);
}
