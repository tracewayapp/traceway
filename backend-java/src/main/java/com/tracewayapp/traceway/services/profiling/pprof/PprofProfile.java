package com.tracewayapp.traceway.services.profiling.pprof;

import java.util.List;
import java.util.Map;

/**
 * A profile in the pprof model, reduced to what is stored: which functions were on the stack, and how much each sample
 * counts in every sample type.
 *
 * @param timeNanos when it was taken, in Unix nanoseconds; 0 when it does not say
 */
public record PprofProfile(List<SampleType> sampleTypes, List<Sample> samples, long timeNanos, long durationNanos) {
    /** A profile that names no function, so there is nothing to show of it. */
    static final PprofProfile WITHOUT_FUNCTIONS = new PprofProfile(List.of(), List.of(), 0, 0);

    public record SampleType(String type, String unit) {}

    /**
     * @param stack leaf first
     * @param values one for each sample type
     * @param labels the text labels, with the first value of each
     */
    public record Sample(List<Location> stack, long[] values, Map<String, String> labels) {}

    /** @param functions the function at this place, after the ones inlined into it */
    public record Location(List<String> functions) {}
}
