package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.services.sdkconfig.opamp.ProtoWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds the bytes of a pprof file. */
public final class PprofFile {
    private final ProtoWriter profile = new ProtoWriter();
    private final Map<String, Integer> strings = new LinkedHashMap<>(Map.of("", 0));
    private int locations;

    /** @param types a name and a unit each */
    public PprofFile(String... types) {
        for (int i = 0; i < types.length; i += 2) {
            profile.message(1, new ProtoWriter().number(1, text(types[i])).number(2, text(types[i + 1])));
        }
    }

    public static PprofFile cpu() {
        return new PprofFile("samples", "count", "cpu", "nanoseconds").time(1_700_000_000_000_000_000L, 5_000_000_000L);
    }

    private int text(String value) {
        Integer known = strings.putIfAbsent(value, strings.size());
        return known == null ? strings.size() - 1 : known;
    }

    public PprofFile time(long nanos, long duration) {
        profile.number(9, nanos).number(10, duration);
        return this;
    }

    /** @param stack root first; functions joined by {@code <} are one location, the inlined one last */
    public PprofFile sample(List<String> stack, Map<String, String> labels, long... values) {
        List<Long> leafFirst = new ArrayList<>();
        for (String functions : stack.reversed()) {
            leafFirst.add((long) location(functions));
        }
        ProtoWriter sample = new ProtoWriter().numbers(1, leafFirst.stream().mapToLong(Long::longValue).toArray()).numbers(2, values);
        labels.forEach((key, value) -> sample.message(3, new ProtoWriter().number(1, text(key)).number(2, text(value))));
        profile.message(2, sample);
        return this;
    }

    /** A sample with a label that holds a number. */
    public PprofFile numbered(List<String> stack, String key, long number, long... values) {
        profile.message(2, new ProtoWriter().numbers(1, location(stack.getLast())).numbers(2, values)
                .message(3, new ProtoWriter().number(1, text(key)).number(3, number)));
        return this;
    }

    private int location(String functions) {
        int id = ++locations;
        ProtoWriter location = new ProtoWriter().number(1, id);
        String[] names = functions.split("<");
        for (int i = names.length - 1; i >= 0; i--) {
            int function = id * 100 + i;
            profile.message(5, new ProtoWriter().number(1, function).number(2, text(names[i])));
            location.message(4, new ProtoWriter().number(1, function));
        }
        profile.message(4, location);
        return id;
    }

    /** Can be asked for once. */
    public byte[] bytes() {
        strings.keySet().forEach(text -> profile.repeatedText(6, text));
        return profile.toByteArray();
    }
}
