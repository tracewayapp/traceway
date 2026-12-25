package com.tracewayapp.traceway.services.profiling.pprof;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.tracewayapp.traceway.services.profiling.pprof.PprofException.UnrecognizedException;
import com.tracewayapp.traceway.services.profiling.pprof.PprofProfile.SampleType;
import com.tracewayapp.traceway.util.IntegerText;
import com.tracewayapp.traceway.util.Strings;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** The heap and contention profiles of Google's Java profilers: settings, samples, then the function at each address. */
final class JavaProfileReader {
    private enum Kind { HEAP, CONTENTION }

    private static final Pattern SETTING = Pattern.compile("([\\w ]+)=([\\w ]+)");
    private static final Pattern SAMPLE = Pattern.compile(" *(\\d+) +(\\d+) +@ +([ x0-9a-f]*)");
    private static final long HEAP_SAMPLING_RATE = 512 << 10;

    private final Kind kind;
    private final String text;
    private int position;
    /** The line the last match was on. */
    private String current = "";
    private List<SampleType> types = List.of();
    private long period;
    private long durationNanos;

    private JavaProfileReader(Kind kind, String text) {
        this.kind = kind;
        this.text = text;
    }

    static PprofProfile read(byte[] data) throws PprofException {
        int headerEnd = 0;
        while (headerEnd < data.length && data[headerEnd] != '\n') {
            headerEnd++;
        }
        if (headerEnd == data.length) {
            throw new UnrecognizedException();
        }
        Kind kind = switch (Strings.trimSpace(new String(data, 0, headerEnd, StandardCharsets.UTF_8))) {
            case "--- heapz 1 ---" -> Kind.HEAP;
            case "--- contentionz 1 ---" -> Kind.CONTENTION;
            default -> throw new UnrecognizedException();
        };
        JavaProfileReader reader = new JavaProfileReader(kind, text(data, headerEnd + 1));
        reader.readSettings();
        List<AddressSample> samples = reader.readSamples();
        return JavaLocations.resolve(reader.types, samples, reader.text.substring(reader.position), reader.durationNanos);
    }

    static String text(byte[] data, int start) {
        return new String(data, start, data.length - start, StandardCharsets.UTF_8);
    }

    /**
     * Runs {@code pattern} over the lines from the current position on, and stops in front of the first other line. A last
     * line without a line feed is left alone too.
     */
    private Matcher nextMatch(Pattern pattern) {
        for (int end = text.indexOf('\n', position); end >= 0; end = text.indexOf('\n', position)) {
            String line = Strings.trimSpace(text.substring(position, end));
            if (!line.isEmpty()) {
                Matcher matcher = pattern.matcher(line);
                if (!matcher.find()) {
                    return null;
                }
                current = line;
                position = end + 1;
                return matcher;
            }
            position = end + 1;
        }
        return null;
    }

    private void readSettings() throws PprofException {
        for (Matcher setting = nextMatch(SETTING); setting != null; setting = nextMatch(SETTING)) {
            String name = Strings.trimSpace(setting.group(1));
            String value = Strings.trimSpace(setting.group(2));
            switch (name) {
                case "format" -> {
                    if (!value.equals("java")) {
                        throw new UnrecognizedException();
                    }
                }
                case "resolution" -> types = kind == Kind.HEAP
                        ? List.of(new SampleType("inuse_objects", "count"), new SampleType("inuse_space", value))
                        : List.of(new SampleType("contentions", "count"), new SampleType("delay", value));
                case "sampling period" -> period = contentionNumber(value);
                case "ms since reset" -> durationNanos = contentionNumber(value) * 1_000_000;
                default -> throw new UnrecognizedException();
            }
        }
    }

    private long contentionNumber(String value) throws PprofException {
        if (kind != Kind.CONTENTION) {
            throw new UnrecognizedException();
        }
        try {
            return IntegerText.parse(value, 0);
        } catch (IntegerText.NumberException e) {
            throw new PprofException("failed to parse attribute " + current + ": " + e.getMessage(), e);
        }
    }

    private List<AddressSample> readSamples() throws PprofException {
        List<AddressSample> samples = new ArrayList<>();
        for (Matcher sample = nextMatch(SAMPLE); sample != null; sample = nextMatch(SAMPLE)) {
            long[] stack;
            try {
                stack = AddressSample.addresses(sample.group(3));
            } catch (PprofException e) {
                throw AddressProfiles.malformed(current, e);
            }
            try {
                samples.add(new AddressSample(stack,
                        scale(IntegerText.parse(sample.group(2), 0), IntegerText.parse(sample.group(1), 0))));
            } catch (IntegerText.NumberException e) {
                throw new PprofException("parsing sample " + current + ": " + e.getMessage(), e);
            }
        }
        return samples;
    }

    /** @param count the second number of the line; the size or delay comes first */
    private long[] scale(long count, long amount) throws PprofException {
        if (kind == Kind.CONTENTION) {
            long factor = period == 0 ? 1 : period;
            return new long[] {count * factor, amount * factor};
        }
        if (count == 0) {
            throw new PprofException("parsing sample " + current + ": second value must be non-zero");
        }
        return AddressSample.scaleHeap(count, amount, HEAP_SAMPLING_RATE);
    }
}
