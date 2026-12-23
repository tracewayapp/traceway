package com.tracewayapp.traceway.symbolication.binary;

/** The bit streams of a Zstandard block that are read from their last byte to their first. */
final class ReverseBits {
    private final Bytes data;
    private final int start;
    private final long origin;
    private int at;
    private int bits;
    private int count;

    /**
     * @param last the last byte of the stream, whose highest bit marks its end
     * @param start where to stop; may lie before the stream when the decoder tolerates foreign bits
     * @param origin where the data is in the input
     */
    ReverseBits(Bytes data, int last, int start, long origin) throws BinaryException {
        this.data = data;
        this.start = start;
        this.origin = origin;
        at = last;
        bits = data.uint8(last);
        if (bits == 0) {
            throw error("zero byte at reverse bit stream start");
        }
        count = 31 - Integer.numberOfLeadingZeros(bits);
    }

    BinaryException error(String message) {
        return Zstd.errorAt(origin + at, message);
    }

    /** @return whether so many bits are available */
    boolean fetch(int wanted) {
        while (count < wanted) {
            if (at <= start) {
                return false;
            }
            bits = bits << 8 | data.uint8(--at);
            count += 8;
        }
        return true;
    }

    int take(int wanted) throws BinaryException {
        if (!fetch(wanted)) {
            throw error(BinaryException.TRUNCATED);
        }
        count -= wanted;
        return bits >>> count & (1 << wanted) - 1;
    }

    /** Decodes a literal with a table whose entries hold the byte and, in the low eight bits, its length. */
    int literal(short[] table, int tableBits) throws BinaryException {
        if (!fetch(tableBits)) {
            throw error("literals Huffman stream out of bits");
        }
        int entry = table[bits >>> count - tableBits & (1 << tableBits) - 1];
        count -= entry & 0xFF;
        return entry >> 8;
    }

    boolean isEmpty() {
        return count == 0;
    }
}
