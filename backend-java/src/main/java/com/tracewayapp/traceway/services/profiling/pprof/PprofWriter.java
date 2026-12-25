package com.tracewayapp.traceway.services.profiling.pprof;

import com.tracewayapp.traceway.repositories.telemetry.ProfileReads.StackValue;
import com.tracewayapp.traceway.services.sdkconfig.opamp.ProtoWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/** Writes stored stacks as a gzipped pprof file with one sample type, for {@code go tool pprof} and the like. */
public final class PprofWriter {
    private final Map<String, Integer> strings = new LinkedHashMap<>();
    /** Every function has one location; both go by the same id. */
    private final Map<String, Integer> functions = new LinkedHashMap<>();
    private final ProtoWriter profile = new ProtoWriter();

    private PprofWriter() {
        text("");
    }

    public static byte[] write(String type, String unit, List<StackValue> stacks) {
        PprofWriter writer = new PprofWriter();
        writer.profile.message(1, writer.sampleType(type.isEmpty() ? "samples" : type, unit.isEmpty() ? "count" : unit));
        stacks.stream().filter(stack -> !stack.stack().isEmpty()).forEach(writer::addSample);
        writer.addTables();
        return gzip(writer.profile.toByteArray());
    }

    private ProtoWriter sampleType(String type, String unit) {
        return new ProtoWriter().number(1, text(type)).number(2, text(unit));
    }

    private void addSample(StackValue stack) {
        long[] leafFirst = stack.stack().reversed().stream().mapToLong(frame -> number(functions, frame) + 1).toArray();
        profile.message(2, new ProtoWriter().numbers(1, leafFirst).numbers(2, stack.value()));
    }

    private void addTables() {
        functions.values().forEach(index ->
                profile.message(4, new ProtoWriter().number(1, index + 1).message(4, new ProtoWriter().number(1, index + 1))));
        functions.forEach((name, index) ->
                profile.message(5, new ProtoWriter().number(1, index + 1).number(2, text(name)).number(3, text(name))));
        strings.keySet().forEach(text -> profile.repeatedText(6, text));
    }

    private int text(String value) {
        return number(strings, value);
    }

    /** The place of a text in a table, at the end when it is new. */
    private static int number(Map<String, Integer> table, String value) {
        Integer next = table.size();
        Integer known = table.putIfAbsent(value, next);
        return known == null ? next : known;
    }

    private static byte[] gzip(byte[] content) {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(file)) {
            out.write(content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return file.toByteArray();
    }
}
