package com.tracewayapp.traceway.symbolication.binary;

/** Zstandard decompression (RFC 8878), without dictionaries. Refuses input with the messages of Go's internal/zstd. */
final class Zstd {
    private static final int MAGIC = 0xFD2FB528;
    private static final int SKIPPABLE_MAGIC = 0x184D2A50;
    private static final int MAX_BLOCK = 128 << 10;
    private static final int MAX_WINDOW = 8 << 20;

    private final Bytes in;
    private int at;
    /** Where the current block or header starts, which errors are relative to. */
    private long blockStart;

    private final OutputBuffer out;
    private int frameStart;
    private boolean inFrame;
    private boolean sawFrame;
    private boolean hasChecksum;
    private boolean knowsSize;
    private long remaining;
    private int windowSize;
    private ZstdBlock blocks;

    private Zstd(Bytes in, long wanted) {
        this.in = in.withOrder(false);
        out = new OutputBuffer(wanted);
    }

    /** Decompresses {@code size} bytes; errors after them do not count, as Go stops reading there. */
    static Bytes decompress(Bytes input, long size) throws BinaryException {
        if (size < 0) {
            throw new BinaryException(BinaryException.TRUNCATED);
        }
        Zstd zstd = new Zstd(input, size);
        while (zstd.out.size() < size) {
            if (!zstd.inFrame && !zstd.frameHeader()) {
                throw new BinaryException(zstd.out.size() == 0 ? BinaryException.END : BinaryException.TRUNCATED);
            }
            zstd.block();
        }
        return zstd.out.toBytes((int) size);
    }

    private BinaryException error(long offset, String message) {
        return errorAt(blockStart + offset, message);
    }

    static BinaryException errorAt(long offset, String message) {
        return new BinaryException("zstd decompression error at " + offset + ": " + message);
    }

    /** Checks that so many bytes follow and moves past them. */
    private int take(int count, long offset) throws BinaryException {
        if (in.length() - at < count) {
            throw error(offset, BinaryException.TRUNCATED);
        }
        at += count;
        return at - count;
    }

    /** @return false at the end of the input */
    private boolean frameHeader() throws BinaryException {
        while (true) {
            if (at == in.length() && sawFrame) {
                return false;
            }
            int magic = in.int32(take(4, 0));
            if (magic == MAGIC) {
                break;
            }
            if ((magic & ~0xF) != SKIPPABLE_MAGIC) {
                throw error(0, "invalid magic number");
            }
            blockStart += 4;
            skipFrame();
            sawFrame = true;
        }
        int descriptor = in.uint8(take(1, 4));
        boolean singleSegment = (descriptor & 0x20) != 0;
        int sizeBytes = 1 << (descriptor >> 6);
        if (sizeBytes == 1 && !singleSegment) {
            sizeBytes = 0;
        }
        if ((descriptor & 0x08) != 0) {
            throw error(4, "reserved bit set in frame header descriptor");
        }
        hasChecksum = (descriptor & 0x04) != 0;
        int dictionaryBytes = (descriptor & 3) == 0 ? 0 : 1 << (descriptor & 3) - 1;
        int windowBytes = singleSegment ? 0 : 1;
        int headerBytes = windowBytes + dictionaryBytes + sizeBytes;
        int header = take(headerBytes, 5);
        long window = singleSegment ? 0 : window(in.uint8(header));
        for (int i = 0; i < dictionaryBytes; i++) {
            if (in.uint8(header + windowBytes + i) != 0) {
                throw error(5, "dictionaries are not supported");
            }
        }
        int size = header + windowBytes + dictionaryBytes;
        knowsSize = sizeBytes > 0;
        remaining = switch (sizeBytes) {
            case 1 -> in.uint8(size);
            case 2 -> 256 + in.uint16(size);
            case 4 -> in.uint32(size);
            case 8 -> in.int64(size);
            default -> 0;
        };
        if (singleSegment) {
            window = remaining;
        }
        windowSize = Long.compareUnsigned(window, MAX_WINDOW) > 0 ? MAX_WINDOW : (int) window;
        blockStart += 5 + headerBytes;
        inFrame = true;
        sawFrame = true;
        frameStart = out.size();
        blocks = new ZstdBlock(out, frameStart, windowSize);
        return true;
    }

    private static long window(int descriptor) {
        long base = 1L << (descriptor >> 3) + 10;
        return base + base / 8 * (descriptor & 7);
    }

    private void skipFrame() throws BinaryException {
        long size = in.uint32(take(4, 0));
        blockStart += 4;
        if (size > in.length() - at) {
            blockStart += in.length() - at;
            throw error(0, BinaryException.TRUNCATED);
        }
        at += (int) size;
        blockStart += size;
    }

    private void block() throws BinaryException {
        int headerAt = take(3, 0);
        int header = in.uint16(headerAt) | in.uint8(headerAt + 2) << 16;
        int size = header >> 3;
        if (size > MAX_BLOCK || windowSize > 0 && size > windowSize) {
            throw error(3, "block size too large");
        }
        int start = out.size();
        // Go counts the block's own bytes twice in what it reports about a finished block.
        int length = 3;
        switch (header >> 1 & 3) {
            case 0 -> {
                int from = take(size, 3);
                out.write(in.array(), in.arrayOffset() + from, size);
                length += size;
                blockStart += length;
            }
            case 1 -> {
                out.fill(in.uint8(take(1, 3)), size);
                length++;
                blockStart += length;
            }
            case 2 -> {
                blockStart += length;
                blocks.decompress(in.slice(take(size, 0), size), blockStart);
                blockStart += size;
            }
            default -> throw error(3, "invalid block type");
        }
        boolean last = (header & 1) != 0;
        int written = out.size() - start;
        finishBlock(last, written, length);
    }

    private void finishBlock(boolean last, int written, int length) throws BinaryException {
        if (knowsSize) {
            if (Long.compareUnsigned(written, remaining) > 0) {
                throw error(length, "too many uncompressed bytes in frame");
            }
            remaining -= written;
        }
        if (!last) {
            return;
        }
        if (knowsSize && remaining != 0) {
            throw error(length, "not enough uncompressed bytes for frame");
        }
        if (hasChecksum) {
            int stored = in.int32(take(4, 0));
            int actual = (int) XxHash64.hash(Bytes.of(out.array()).slice(frameStart, out.size() - frameStart));
            if (stored != actual) {
                throw error(0, "invalid checksum: got " + hex(actual) + " want " + hex(stored));
            }
            blockStart += 4;
        }
        inFrame = false;
    }

    private static String hex(int value) {
        return "0x" + Integer.toHexString(value);
    }
}
