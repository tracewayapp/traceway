package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.services.profiling.DecodedProfile.Meta;
import com.tracewayapp.traceway.services.profiling.DecodedProfile.SampleType;
import com.tracewayapp.traceway.services.profiling.pprof.PprofException;
import com.tracewayapp.traceway.services.profiling.pprof.PprofProfile;
import com.tracewayapp.traceway.services.profiling.pprof.PprofReader;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/** Reads the profiles of the native upload. */
final class PprofDecoder {
    private PprofDecoder() {}

    static DecodedProfile decode(IngestContext context, byte[] upload) throws PprofException {
        PprofProfile profile = PprofReader.read(upload);
        Map<String, SampleType> types = new HashMap<>();
        for (PprofProfile.SampleType type : profile.sampleTypes()) {
            types.put(type.type(), new SampleType(type.type(), type.unit()));
        }
        DecodedProfile.Totals totals = new DecodedProfile.Totals();
        for (PprofProfile.Sample sample : profile.samples()) {
            CallStack stack = CallStack.leafFirst(
                    sample.stack().stream().flatMap(location -> location.functions().stream()).toList());
            if (stack.isEmpty()) {
                continue;
            }
            Map<String, String> labels = new HashMap<>(sample.labels());
            labels.keySet().removeIf(key -> !context.labels().allows(key));
            for (int i = 0; i < sample.values().length; i++) {
                String type = profile.sampleTypes().get(i).type();
                if (!type.isEmpty() && sample.values()[i] != 0) {
                    totals.add(types.get(type), stack, labels, sample.values()[i]);
                }
            }
        }
        Instant start = profile.timeNanos() > 0 ? Instant.EPOCH.plusNanos(profile.timeNanos()) : context.receivedAt();
        return totals.profile(Meta.of(context, context.defaultService(), start, profile.durationNanos()));
    }
}
