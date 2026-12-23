package com.tracewayapp.traceway.symbolication.flat;

import com.tracewayapp.traceway.symbolication.Frame;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * The artifact of a native symbol file: address ranges with the functions inlined into each other there, innermost
 * first. Dart and iOS symbols share the layout and differ in magic and in what the two bases mean.
 *
 * <pre>
 * header   magic, version, two bases (8 bytes each), range, frame, file and function counts, build id length, 0
 * ranges   start, end (8 bytes each), first frame, frame count
 * frames   file, line, column, function
 * files, functions, build id
 * </pre>
 */
public final class AddressArtifact {
    private static final int HEADER_BYTES = 48;
    private static final int RANGE_BYTES = 24;
    private static final int FRAME_BYTES = 16;

    private AddressArtifact() {}

    public enum Format {
        /** The bases are the isolate and the VM instructions. */
        DART("TWDF", 3),
        /** The first base is the address of the text segment. */
        IOS("TWIO", 1);

        private final String magic;
        private final int version;

        Format(String magic, int version) {
            this.magic = magic;
            this.version = version;
        }
    }

    private record Range(long start, long end, int firstFrame, int frames) {}

    /** Collects the ranges of a symbol file. */
    public static final class Builder {
        private final List<Range> ranges = new ArrayList<>();
        private final FlatWriter frameRecords = new FlatWriter(1024);
        private final FlatWriter.Strings files = new FlatWriter.Strings();
        private final FlatWriter.Strings functions = new FlatWriter.Strings();
        private int frameCount;

        /** @return whether the last range ended here, so that {@link #extend} can go on with it */
        public boolean endsAt(long address) {
            return !ranges.isEmpty() && ranges.getLast().end == address;
        }

        public void extend(long end) {
            Range last = ranges.removeLast();
            ranges.add(new Range(last.start, end, last.firstFrame, last.frames));
        }

        public void add(long start, long end, List<Frame> frames) {
            ranges.add(new Range(start, end, frameCount, frames.size()));
            for (Frame frame : frames) {
                frameRecords.int32(files.intern(frame.file())).int32(frame.line()).int32(frame.column())
                        .int32(functions.intern(frame.function()));
            }
            frameCount += frames.size();
        }

        public byte[] build(Format format, long firstBase, long secondBase, String buildId) {
            ranges.sort(Comparator.comparingLong(range -> range.start ^ Long.MIN_VALUE));
            byte[] id = buildId.getBytes(StandardCharsets.UTF_8);
            byte[] frames = frameRecords.toByteArray();
            FlatWriter out = new FlatWriter(Math.addExact(HEADER_BYTES + frames.length,
                    Math.multiplyExact(ranges.size(), RANGE_BYTES)));
            out.magic(format.magic).int32(format.version).int64(firstBase).int64(secondBase)
                    .int32(ranges.size()).int32(frameCount).int32(files.count()).int32(functions.count())
                    .int32(id.length).int32(0);
            for (Range range : ranges) {
                out.int64(range.start).int64(range.end).int32(range.firstFrame).int32(range.frames);
            }
            return out.bytes(frames).strings(files).strings(functions).bytes(id).toByteArray();
        }
    }

    /** An artifact whose layout has been checked. */
    public static final class Lookup {
        private final FlatReader data;
        private final int ranges;
        private final long framesOffset;
        private final long frames;
        private final FlatReader.Strings files;
        private final FlatReader.Strings functions;

        private Lookup(FlatReader data, int ranges, long framesOffset, long frames, FlatReader.Strings files,
                FlatReader.Strings functions) {
            this.data = data;
            this.ranges = ranges;
            this.framesOffset = framesOffset;
            this.frames = frames;
            this.files = files;
            this.functions = functions;
        }

        public long firstBase() {
            return data.int64(8);
        }

        public long secondBase() {
            return data.int64(16);
        }

        /** The functions at the address, innermost first; empty when the symbols do not cover it. */
        public List<Frame> at(long address) {
            int found = FlatReader.firstWhere(ranges, i -> Long.compareUnsigned(data.int64(range(i)), address) > 0) - 1;
            if (found < 0 || Long.compareUnsigned(address, data.int64(range(found) + 8)) >= 0) {
                return List.of();
            }
            long first = data.unsigned(range(found) + 16);
            long count = data.unsigned(range(found) + 20);
            if (first + count > frames) {
                return List.of();
            }
            List<Frame> result = new ArrayList<>();
            for (long i = first; i < first + count; i++) {
                long record = framesOffset + i * FRAME_BYTES;
                result.add(new Frame(functions.get(data.int32(record + 12)).orElse(""),
                        files.get(data.int32(record)).orElse(""), data.int32(record + 4), data.int32(record + 8)));
            }
            return result;
        }

        private static long range(int i) {
            return HEADER_BYTES + (long) i * RANGE_BYTES;
        }
    }

    /** @return empty when the bytes are not an artifact of this format and version */
    public static Optional<Lookup> open(Format format, ByteBuffer artifact) {
        FlatReader data = new FlatReader(artifact);
        if (!data.hasMagic(format.magic, format.version, HEADER_BYTES)) {
            return Optional.empty();
        }
        long ranges = data.unsigned(24);
        long frames = data.unsigned(28);
        long framesOffset = HEADER_BYTES + ranges * RANGE_BYTES;
        return data.strings(framesOffset + frames * FRAME_BYTES, data.unsigned(32))
                .flatMap(files -> data.strings(files.end(), data.unsigned(36)).map(functions ->
                        new Lookup(data, (int) ranges, framesOffset, frames, files, functions)));
    }
}
