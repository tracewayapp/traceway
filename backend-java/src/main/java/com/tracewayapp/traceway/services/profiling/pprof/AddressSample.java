package com.tracewayapp.traceway.services.profiling.pprof;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.tracewayapp.traceway.util.IntegerText;
import java.util.ArrayList;
import java.util.List;

/** A sample whose stack is addresses, leaf first, as every format before protobuf writes it. */
record AddressSample(long[] stack, long[] values) {
    private static final Pattern HEX = Pattern.compile("0x[0-9a-f]+");
    private static final double LONG_RANGE = 0x1p63;

    static long[] addresses(String text) throws PprofException {
        List<Long> addresses = new ArrayList<>();
        Matcher matcher = HEX.matcher(text);
        while (matcher.find()) {
            try {
                addresses.add(IntegerText.parseUnsigned(matcher.group(), 0));
            } catch (IntegerText.NumberException e) {
                throw new PprofException("failed to parse as hex 64-bit number: " + matcher.group());
            }
        }
        return addresses.stream().mapToLong(Long::longValue).toArray();
    }

    /** The heap that {@code count} sampled objects of {@code size} bytes stand for ({@code scaleHeapSample}). */
    static long[] scaleHeap(long count, long size, long rate) {
        if (count == 0 || size == 0) {
            return new long[] {0, 0};
        }
        if (rate <= 1) {
            return new long[] {count, size};
        }
        double average = (double) size / count;
        double scale = 1 / (1 - Math.exp(-average / rate));
        return new long[] {toLong(count * scale), toLong(size * scale)};
    }

    /** Go's conversion on amd64: what does not fit is the smallest number, where Java's cast takes the nearest. */
    private static long toLong(double value) {
        return value >= -LONG_RANGE && value < LONG_RANGE ? (long) value : Long.MIN_VALUE;
    }
}
