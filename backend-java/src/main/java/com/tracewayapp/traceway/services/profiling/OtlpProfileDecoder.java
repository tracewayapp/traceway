package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.services.profiling.DecodedProfile.Meta;
import com.tracewayapp.traceway.services.profiling.DecodedProfile.SampleType;
import io.opentelemetry.proto.collector.profiles.v1development.ExportProfilesServiceRequest;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.profiles.v1development.KeyValueAndUnit;
import io.opentelemetry.proto.profiles.v1development.Line;
import io.opentelemetry.proto.profiles.v1development.Profile;
import io.opentelemetry.proto.profiles.v1development.ProfilesDictionary;
import io.opentelemetry.proto.profiles.v1development.ResourceProfiles;
import io.opentelemetry.proto.profiles.v1development.Sample;
import io.opentelemetry.proto.profiles.v1development.ScopeProfiles;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads an OTLP profile export. Its profiles name functions, stacks and attributes by their place in tables they share;
 * place 0 is how they say "none".
 */
final class OtlpProfileDecoder {
    private final IngestContext context;
    private final ProfilesDictionary dictionary;
    private final Map<Integer, CallStack> stacks = new HashMap<>();

    private OtlpProfileDecoder(IngestContext context, ProfilesDictionary dictionary) {
        this.context = context;
        this.dictionary = dictionary;
    }

    static List<DecodedProfile> decode(IngestContext context, ExportProfilesServiceRequest export) {
        if (!export.hasDictionary()) {
            return List.of();
        }
        OtlpProfileDecoder decoder = new OtlpProfileDecoder(context, export.getDictionary());
        List<DecodedProfile> decoded = new ArrayList<>();
        for (ResourceProfiles resource : export.getResourceProfilesList()) {
            String named = serviceName(resource.getResource().getAttributesList());
            String service = named.isEmpty() ? context.defaultService() : named;
            for (ScopeProfiles scope : resource.getScopeProfilesList()) {
                for (Profile profile : scope.getProfilesList()) {
                    SampleType type = decoder.sampleType(profile);
                    if (!type.name().isEmpty()) {
                        decoded.add(decoder.decode(service, type, profile));
                    }
                }
            }
        }
        return decoded;
    }

    private static String serviceName(List<KeyValue> attributes) {
        return attributes.stream()
                .filter(attribute -> attribute.getKey().equals("service.name") && attribute.getValue().hasStringValue())
                .map(attribute -> attribute.getValue().getStringValue())
                .findFirst().orElse("");
    }

    private SampleType sampleType(Profile profile) {
        return new SampleType(text(profile.getSampleType().getTypeStrindex()), text(profile.getSampleType().getUnitStrindex()));
    }

    private DecodedProfile decode(String service, SampleType type, Profile profile) {
        DecodedProfile.Totals totals = new DecodedProfile.Totals();
        for (Sample sample : profile.getSamplesList()) {
            CallStack stack = stacks.computeIfAbsent(sample.getStackIndex(), this::stack);
            long value = value(sample);
            if (!stack.isEmpty() && value != 0) {
                totals.add(type, stack, labels(sample.getAttributeIndicesList()), value);
            }
        }
        long nanos = profile.getTimeUnixNano();
        Instant start = nanos == 0 ? context.receivedAt() : Instant.EPOCH.plusNanos(nanos);
        return totals.profile(Meta.of(context, service, start, profile.getDurationNano()));
    }

    /** A sample with only timestamps counts one for each. */
    private static long value(Sample sample) {
        return sample.getValuesCount() == 0
                ? sample.getTimestampsUnixNanoCount()
                : sample.getValuesList().stream().mapToLong(Long::longValue).sum();
    }

    private CallStack stack(int index) {
        List<String> frames = new ArrayList<>();
        if (names(index, dictionary.getStackTableCount())) {
            for (int location : dictionary.getStackTable(index).getLocationIndicesList()) {
                if (names(location, dictionary.getLocationTableCount())) {
                    for (Line line : dictionary.getLocationTable(location).getLinesList()) {
                        String function = function(line.getFunctionIndex());
                        if (!function.isEmpty()) {
                            frames.add(function);
                        }
                    }
                }
            }
        }
        return CallStack.leafFirst(frames);
    }

    private String function(int index) {
        return names(index, dictionary.getFunctionTableCount()) ? text(dictionary.getFunctionTable(index).getNameStrindex()) : "";
    }

    private Map<String, String> labels(List<Integer> attributes) {
        Map<String, String> labels = new HashMap<>();
        for (int index : attributes) {
            if (index >= 0 && index < dictionary.getAttributeTableCount()) {
                KeyValueAndUnit attribute = dictionary.getAttributeTable(index);
                String key = text(attribute.getKeyStrindex());
                if (context.labels().allows(key) && attribute.getValue().hasStringValue()) {
                    labels.put(key, attribute.getValue().getStringValue());
                }
            }
        }
        return labels;
    }

    private static boolean names(int index, int tableSize) {
        return index > 0 && index < tableSize;
    }

    private String text(int index) {
        return index >= 0 && index < dictionary.getStringTableCount() ? dictionary.getStringTable(index) : "";
    }
}
