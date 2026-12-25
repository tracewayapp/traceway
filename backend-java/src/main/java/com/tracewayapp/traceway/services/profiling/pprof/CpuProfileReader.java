package com.tracewayapp.traceway.services.profiling.pprof;

import com.tracewayapp.traceway.services.profiling.pprof.PprofException.UnrecognizedException;
import com.tracewayapp.traceway.services.profiling.pprof.PprofProfile.SampleType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The binary CPU profile of gperftools: machine words of either size and byte order, then text. */
final class CpuProfileReader {
    private static final int JAVA = 1;

    /** Reads words; past the end it gives 0 and is exhausted. */
    private static final class Words {
        private final ByteBuffer data;
        private final int size;
        private boolean exhausted;

        Words(byte[] data, int size, ByteOrder order) {
            this.data = ByteBuffer.wrap(data).order(order);
            this.size = size;
        }

        long next() {
            if (exhausted || data.remaining() < size) {
                exhausted = true;
                return 0;
            }
            return size == Integer.BYTES ? Integer.toUnsignedLong(data.getInt()) : data.getLong();
        }

        boolean hasMore() {
            return !exhausted && data.hasRemaining();
        }

        int remaining() {
            return exhausted ? 0 : data.remaining();
        }

        int position() {
            return exhausted ? data.capacity() : data.position();
        }
    }

    private CpuProfileReader() {}

    static PprofProfile read(byte[] data) throws PprofException {
        for (int size : new int[] {Integer.BYTES, Long.BYTES}) {
            for (ByteOrder order : List.of(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
                Words words = new Words(data, size, order);
                long[] header = {words.next(), words.next(), words.next(), words.next(), words.next()};
                boolean known = header[0] == 0 && header[1] == 3 && (header[2] == 0 || header[2] == JAVA) && header[3] != 0
                        && header[4] == 0;
                if (!words.exhausted && known) {
                    return readSamples(data, words, header[2] == JAVA, header[3] * 1000);
                }
            }
        }
        throw new UnrecognizedException();
    }

    private static PprofProfile readSamples(byte[] data, Words words, boolean java, long periodNanos) throws PprofException {
        List<AddressSample> samples = new ArrayList<>();
        while (words.hasMore()) {
            long count = words.next();
            long depth = words.next();
            if (words.exhausted || Long.compareUnsigned(depth, words.remaining() / 4) > 0) {
                throw new UnrecognizedException();
            }
            long[] stack = new long[(int) depth];
            Arrays.setAll(stack, i -> words.next());
            if (count == 0 && depth == 1 && stack[0] == 0) {
                break;
            }
            samples.add(new AddressSample(stack, new long[] {count, count * periodNanos}));
        }
        if (!java) {
            new Scanner(data, words.position()).skipRest();
            return PprofProfile.WITHOUT_FUNCTIONS;
        }
        String locations = JavaProfileReader.text(data, words.position());
        return JavaLocations.resolve(List.of(new SampleType("samples", "count"), new SampleType("cpu", "nanoseconds")), samples,
                locations, 0);
    }
}
