package com.tracewayapp.traceway.services.profiling.pprof;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.tracewayapp.traceway.services.profiling.pprof.PprofProfile.Location;
import com.tracewayapp.traceway.services.profiling.pprof.PprofProfile.Sample;
import com.tracewayapp.traceway.services.profiling.pprof.PprofProfile.SampleType;
import com.tracewayapp.traceway.util.IntegerText;
import com.tracewayapp.traceway.util.Strings;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The section of a Java profile that names the function at each address, such as {@code 0xa com.Foo.bar (Foo.java:3)}. */
final class JavaLocations {
    private static final Pattern LOCATION = Pattern.compile("^\\s*0x([[:xdigit:]]+)\\s+(.*)\\s*$");
    private static final Pattern FILE_AND_LINE = Pattern.compile("^(.*)\\s+\\((.+):(-?[[:digit:]]+)\\)$");
    private static final Pattern PATH = Pattern.compile("^(.*)\\s+\\((.*)\\)$");

    private JavaLocations() {}

    /** The profile these samples and their locations make. An address without a name adds no function to its stack. */
    static PprofProfile resolve(List<SampleType> types, List<AddressSample> samples, String section, long durationNanos)
            throws PprofException {
        Set<Long> sampled = new HashSet<>();
        samples.forEach(sample -> Arrays.stream(sample.stack()).forEach(sampled::add));
        Map<Long, String> names = names(section, sampled);
        if (types.isEmpty() && !samples.isEmpty()) {
            throw new PprofException("missing sample type information");
        }
        Map<Long, Location> locations = new HashMap<>();
        sampled.forEach(address -> locations.put(address,
                new Location(names.containsKey(address) ? List.of(names.get(address)) : List.of())));
        List<Sample> resolved = samples.stream()
                .map(sample -> new Sample(Arrays.stream(sample.stack()).mapToObj(locations::get).toList(),
                        sample.values(), Map.of()))
                .toList();
        return new PprofProfile(types, resolved, 0, durationNanos);
    }

    private static Map<Long, String> names(String section, Set<Long> sampled) throws PprofException {
        Map<Long, String> names = new HashMap<>();
        for (String raw : section.split("\n")) {
            String line = Strings.trimSpace(raw);
            Matcher location = LOCATION.matcher(line);
            if (!location.find()) {
                continue;
            }
            long address;
            try {
                address = IntegerText.parseUnsigned(location.group(1), 16);
            } catch (IntegerText.NumberException e) {
                throw new PprofException("parsing sample " + line + ": " + e.getMessage(), e);
            }
            if (sampled.contains(address)) {
                names.put(address, function(location.group(2)));
            }
        }
        return names;
    }

    private static String function(String description) {
        for (Pattern pattern : List.of(FILE_AND_LINE, PATH)) {
            Matcher matcher = pattern.matcher(description);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return description.contains("generated stub/JIT") ? "STUB" : description;
    }
}
