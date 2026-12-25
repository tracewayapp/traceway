package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.util.Strings;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One profile, with the samples of a type that share their stack and their labels added up. */
record DecodedProfile(Meta meta, List<CallStack> stacks, List<Sample> samples) {
    record Meta(String service, String serverName, String appVersion, Instant start, Instant end) {
        static Meta of(IngestContext context, String service, Instant start, long durationNanos) {
            return new Meta(service, context.serverName(), context.appVersion(), start,
                    start.plusNanos(Math.max(0, durationNanos)));
        }
    }

    record SampleType(String name, String unit) {
        /** A profile of what there is at one moment, which cannot be added up over time. The name is all that tells. */
        boolean isGauge() {
            String lower = Strings.toLower(name);
            return switch (lower) {
                case "goroutine", "goroutines", "threads" -> true;
                default -> lower.contains("inuse") || lower.contains("in_use") || lower.contains("live");
            };
        }
    }

    record Sample(SampleType type, long stackHash, Map<String, String> labels, long value) {}

    /** Adds samples up while a profile is read. */
    static final class Totals {
        private record Series(String type, long stackHash, Map<String, String> labels) {}

        private final Map<String, SampleType> types = new LinkedHashMap<>();
        private final Map<Series, Long> values = new LinkedHashMap<>();
        private final Map<Long, CallStack> stacks = new LinkedHashMap<>();

        /** @param labels the allowed ones; they do not change afterwards */
        void add(SampleType type, CallStack stack, Map<String, String> labels, long value) {
            types.put(type.name(), type);
            stacks.put(stack.hash(), stack);
            values.merge(new Series(type.name(), stack.hash(), labels), value, Long::sum);
        }

        DecodedProfile profile(Meta meta) {
            List<Sample> samples = new ArrayList<>(values.size());
            values.forEach((series, value) ->
                    samples.add(new Sample(types.get(series.type()), series.stackHash(), series.labels(), value)));
            return new DecodedProfile(meta, List.copyOf(stacks.values()), samples);
        }
    }
}
