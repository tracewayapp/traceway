package com.tracewayapp.traceway.services.profiling.pprof;

import com.tracewayapp.traceway.services.profiling.pprof.PprofProfile.Location;
import com.tracewayapp.traceway.services.profiling.pprof.PprofProfile.Sample;
import com.tracewayapp.traceway.services.profiling.pprof.PprofProfile.SampleType;
import com.tracewayapp.traceway.services.profiling.pprof.WireReader.WireException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A profile as {@code profile.proto} stores it: tables that name each other by id, and text by its place in one table. */
final class ProtoProfile {
    private record TypeRef(long type, long unit) {}

    private record LabelRef(long key, long text) {}

    private record SampleRef(List<Long> locations, long[] values, List<LabelRef> labels) {}

    private record LocationRef(long id, List<Long> functions) {}

    private record FunctionRef(long id, long name) {}

    private final List<String> strings = new ArrayList<>();
    private final List<TypeRef> types = new ArrayList<>();
    private final List<SampleRef> samples = new ArrayList<>();
    private final List<LocationRef> locations = new ArrayList<>();
    private final List<FunctionRef> functions = new ArrayList<>();
    private final List<Long> mappingIds = new ArrayList<>();
    /**
     * The range of every place that names a text, including the ones nothing is read from: a wrong one makes the profile
     * unreadable. Absent fields point at entry 0, so there always has to be that one.
     */
    private long lowestText;
    private long highestText;
    private long timeNanos;
    private long durationNanos;

    private ProtoProfile() {}

    static ProtoProfile read(byte[] data) throws WireException, PprofException {
        ProtoProfile profile = new ProtoProfile();
        WireReader in = new WireReader(data);
        while (in.next()) {
            profile.readField(in);
        }
        if (profile.lowestText < 0 || profile.highestText >= profile.strings.size()) {
            throw new WireException("malformed profile format");
        }
        return profile;
    }

    private void refersToText(long ref) {
        lowestText = Math.min(lowestText, ref);
        highestText = Math.max(highestText, ref);
    }

    private void readField(WireReader in) throws WireException, PprofException {
        switch (in.field()) {
            case 1 -> types.add(readType(in.message()));
            case 2 -> samples.add(readSample(in.message()));
            case 3 -> mappingIds.add(readMapping(in.message()));
            case 4 -> locations.add(readLocation(in.message()));
            case 5 -> functions.add(readFunction(in.message()));
            case 6 -> {
                strings.add(in.text());
                if (!strings.getFirst().isEmpty()) {
                    throw new WireException("string_table[0] must be ''");
                }
            }
            case 7, 8, 14, 15 -> refersToText(in.number());
            case 9 -> {
                if (timeNanos != 0) {
                    throw new PprofException("concatenated profiles detected");
                }
                timeNanos = in.number();
            }
            case 10 -> durationNanos = in.number();
            case 11 -> readType(in.message());
            case 12 -> in.number();
            case 13 -> in.numbers(this::refersToText);
            default -> {
                // A field of a newer format.
            }
        }
    }

    private TypeRef readType(WireReader in) throws WireException {
        long type = 0;
        long unit = 0;
        while (in.next()) {
            switch (in.field()) {
                case 1 -> type = in.number();
                case 2 -> unit = in.number();
                default -> {
                }
            }
        }
        refersToText(type);
        refersToText(unit);
        return new TypeRef(type, unit);
    }

    private SampleRef readSample(WireReader in) throws WireException {
        List<Long> stack = new ArrayList<>();
        List<Long> values = new ArrayList<>();
        List<LabelRef> labels = new ArrayList<>();
        while (in.next()) {
            switch (in.field()) {
                case 1 -> in.numbers(stack::add);
                case 2 -> in.numbers(values::add);
                case 3 -> labels.add(readLabel(in.message()));
                default -> {
                }
            }
        }
        return new SampleRef(stack, values.stream().mapToLong(Long::longValue).toArray(), labels);
    }

    private LabelRef readLabel(WireReader in) throws WireException {
        long key = 0;
        long text = 0;
        long unit = 0;
        while (in.next()) {
            switch (in.field()) {
                case 1 -> key = in.number();
                case 2 -> text = in.number();
                case 3 -> in.number();
                case 4 -> unit = in.number();
                default -> {
                }
            }
        }
        refersToText(key);
        refersToText(text != 0 ? text : unit);
        return new LabelRef(key, text);
    }

    /** Returns the id. */
    private long readMapping(WireReader in) throws WireException {
        long id = 0;
        long file = 0;
        long build = 0;
        while (in.next()) {
            switch (in.field()) {
                case 1 -> id = in.number();
                case 5 -> file = in.number();
                case 6 -> build = in.number();
                case 2, 3, 4, 7, 8, 9, 10 -> in.number();
                default -> {
                }
            }
        }
        refersToText(file);
        refersToText(build);
        return id;
    }

    private static LocationRef readLocation(WireReader in) throws WireException {
        long id = 0;
        List<Long> lines = new ArrayList<>(1);
        while (in.next()) {
            switch (in.field()) {
                case 1 -> id = in.number();
                case 4 -> lines.add(readLine(in.message()));
                case 2, 3, 5 -> in.number();
                default -> {
                }
            }
        }
        return new LocationRef(id, lines);
    }

    /** Returns the function's id. */
    private static long readLine(WireReader in) throws WireException {
        long function = 0;
        while (in.next()) {
            switch (in.field()) {
                case 1 -> function = in.number();
                case 2, 3 -> in.number();
                default -> {
                }
            }
        }
        return function;
    }

    private FunctionRef readFunction(WireReader in) throws WireException {
        long id = 0;
        long name = 0;
        long system = 0;
        long file = 0;
        while (in.next()) {
            switch (in.field()) {
                case 1 -> id = in.number();
                case 2 -> name = in.number();
                case 3 -> system = in.number();
                case 4 -> file = in.number();
                case 5 -> in.number();
                default -> {
                }
            }
        }
        refersToText(name);
        refersToText(system);
        refersToText(file);
        return new FunctionRef(id, name);
    }

    /** Replaces the ids by what they name. A profile whose ids do not add up is refused ({@code Profile.CheckValid}). */
    PprofProfile resolve() throws PprofException {
        Map<Long, String> names = new HashMap<>();
        functions.forEach(function -> names.put(function.id(), text(function.name())));
        Map<Long, Location> places = new HashMap<>();
        for (LocationRef location : locations) {
            // A line without a function is refused below.
            places.put(location.id(), new Location(location.functions().stream().map(names::get).toList()));
        }
        List<Sample> resolved = resolveSamples(places);
        checkIds("mapping", "ID", mappingIds);
        checkIds("function", "ID", functions.stream().map(FunctionRef::id).toList());
        checkLocations(names.keySet());
        return new PprofProfile(types.stream().map(type -> new SampleType(text(type.type()), text(type.unit()))).toList(),
                resolved, timeNanos, durationNanos);
    }

    private List<Sample> resolveSamples(Map<Long, Location> places) throws PprofException {
        if (types.isEmpty() && !samples.isEmpty()) {
            throw new PprofException("missing sample type information");
        }
        List<Sample> resolved = new ArrayList<>(samples.size());
        for (SampleRef sample : samples) {
            if (sample.values().length != types.size()) {
                throw new PprofException("mismatch: sample has " + sample.values().length
                        + " values vs. " + types.size() + " types");
            }
            List<Location> stack = new ArrayList<>(sample.locations().size());
            for (long id : sample.locations()) {
                Location location = places.get(id);
                if (location == null) {
                    throw new PprofException("sample has nil location");
                }
                stack.add(location);
            }
            resolved.add(new Sample(stack, sample.values(), textLabels(sample.labels())));
        }
        return resolved;
    }

    private Map<String, String> textLabels(List<LabelRef> labels) {
        Map<String, String> texts = new HashMap<>();
        for (LabelRef label : labels) {
            if (label.text() != 0) {
                texts.putIfAbsent(text(label.key()), text(label.text()));
            }
        }
        return texts;
    }

    private void checkLocations(Set<Long> known) throws PprofException {
        Set<Long> seen = new HashSet<>();
        for (LocationRef location : locations) {
            checkId("location", "id", location.id(), seen);
            for (long function : location.functions()) {
                if (function == 0 || !known.contains(function)) {
                    throw new PprofException("location id: " + Long.toUnsignedString(location.id())
                            + " has a line with nil function");
                }
            }
        }
    }

    private static void checkIds(String table, String word, List<Long> ids) throws PprofException {
        Set<Long> seen = new HashSet<>();
        for (long id : ids) {
            checkId(table, word, id, seen);
        }
    }

    private static void checkId(String table, String word, long id, Set<Long> seen) throws PprofException {
        if (id == 0) {
            throw new PprofException("found " + table + " with reserved " + word + "=0");
        }
        if (!seen.add(id)) {
            throw new PprofException("multiple " + table + "s with same id: " + Long.toUnsignedString(id));
        }
    }

    private String text(long ref) {
        return strings.get((int) ref);
    }
}
