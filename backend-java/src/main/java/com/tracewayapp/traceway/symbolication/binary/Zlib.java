package com.tracewayapp.traceway.symbolication.binary;

import java.util.zip.Adler32;

/**
 * Zlib decompression. The JDK has it too, but does not say where the input is corrupt, which is what an upload answers.
 */
final class Zlib {
    private static final int MAX_WINDOW = 32768;
    private static final int END_OF_BLOCK = 256;
    private static final int MAX_LITERAL_CODES = 286;
    private static final int MAX_DISTANCE_CODES = 30;
    private static final int[] CODE_LENGTH_ORDER =
            {16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15};
    private static final Huffman FIXED_LITERALS = fixedLiterals();

    private final byte[] in;
    private final int start;
    private final int end;
    private int at;
    private int bits;
    private int bitCount;

    private final OutputBuffer out;
    private final long wanted;
    private boolean finalBlock;

    private Zlib(Bytes input, long wanted) {
        in = input.array();
        start = input.arrayOffset() + 2;
        at = start;
        end = input.arrayOffset() + input.length();
        out = new OutputBuffer(wanted);
        this.wanted = wanted;
    }

    /**
     * Decompresses {@code size} bytes. Go stops reading there; only with {@code toTheEnd} does an error right after the
     * last byte count, such as a wrong checksum.
     */
    static Bytes inflate(Bytes input, long size, boolean toTheEnd) throws BinaryException {
        if (input.length() < 2) {
            throw truncated();
        }
        int method = input.uint8(0);
        int flags = input.uint8(1);
        if ((method & 0x0F) != 8 || method >> 4 > 7 || (method << 8 | flags) % 31 != 0) {
            throw new BinaryException("zlib: invalid header");
        }
        if ((flags & 0x20) != 0) {
            throw input.length() < 6 ? truncated() : new BinaryException("zlib: invalid dictionary");
        }
        if (size < 0) {
            throw truncated();
        }
        return size == 0 ? Bytes.of(new byte[0]) : new Zlib(input, size).run(toTheEnd);
    }

    private static BinaryException truncated() {
        return new BinaryException(BinaryException.TRUNCATED);
    }

    private BinaryException corrupt() {
        return new BinaryException("flate: corrupt input before offset " + (at - start));
    }

    private Bytes run(boolean toTheEnd) throws BinaryException {
        // Go hands out a full window before it looks at what comes next.
        boolean lateErrorsCount = toTheEnd && wanted % MAX_WINDOW != 0;
        try {
            while (!finalBlock && out.size() <= wanted) {
                block();
            }
        } catch (BinaryException e) {
            if (out.size() < wanted || out.size() == wanted && lateErrorsCount) {
                throw e;
            }
        }
        boolean ended = finalBlock && out.size() <= wanted;
        if (ended && (out.size() < wanted || lateErrorsCount)) {
            checkSum();
        }
        if (out.size() < wanted) {
            throw new BinaryException(out.size() == 0 ? BinaryException.END : BinaryException.TRUNCATED);
        }
        return out.toBytes((int) wanted);
    }

    private void checkSum() throws BinaryException {
        if (end - at < 4) {
            throw truncated();
        }
        Adler32 sum = new Adler32();
        sum.update(out.array(), 0, out.size());
        int stored = (in[at] & 0xFF) << 24 | (in[at + 1] & 0xFF) << 16 | (in[at + 2] & 0xFF) << 8 | in[at + 3] & 0xFF;
        if (stored != (int) sum.getValue()) {
            throw new BinaryException("zlib: invalid checksum");
        }
    }

    private void need(int count) throws BinaryException {
        while (bitCount < count) {
            if (at >= end) {
                throw truncated();
            }
            bits |= (in[at++] & 0xFF) << bitCount;
            bitCount += 8;
        }
    }

    private int take(int count) throws BinaryException {
        need(count);
        int value = bits & (1 << count) - 1;
        bits >>>= count;
        bitCount -= count;
        return value;
    }

    private void block() throws BinaryException {
        int header = take(3);
        switch (header >> 1) {
            case 0 -> stored();
            case 1 -> compressed(FIXED_LITERALS, null);
            case 2 -> dynamic();
            default -> throw corrupt();
        }
        finalBlock = (header & 1) != 0;
    }

    private void stored() throws BinaryException {
        bits = 0;
        bitCount = 0;
        if (end - at < 4) {
            at = end;
            throw truncated();
        }
        int length = in[at] & 0xFF | (in[at + 1] & 0xFF) << 8;
        int inverted = in[at + 2] & 0xFF | (in[at + 3] & 0xFF) << 8;
        at += 4;
        if (inverted != (~length & 0xFFFF)) {
            throw corrupt();
        }
        int available = Math.min(length, end - at);
        out.write(in, at, available);
        at += available;
        if (available < length) {
            throw truncated();
        }
    }

    private void dynamic() throws BinaryException {
        need(14);
        int literalCodes = (bits & 0x1F) + 257;
        if (literalCodes > MAX_LITERAL_CODES) {
            throw corrupt();
        }
        int distanceCodes = (bits >>> 5 & 0x1F) + 1;
        if (distanceCodes > MAX_DISTANCE_CODES) {
            throw corrupt();
        }
        int lengthCodes = (bits >>> 10 & 0xF) + 4;
        take(14);
        int[] codeLengths = new int[CODE_LENGTH_ORDER.length];
        for (int i = 0; i < lengthCodes; i++) {
            codeLengths[CODE_LENGTH_ORDER[i]] = take(3);
        }
        Huffman lengthTree = tree(codeLengths, 0, codeLengths.length);
        int[] lengths = codeLengths(lengthTree, literalCodes + distanceCodes);
        Huffman literals = tree(lengths, 0, literalCodes);
        Huffman distances = tree(lengths, literalCodes, literalCodes + distanceCodes);
        // Every block ends with this code, so its length can be read at once without reading past the stream.
        literals.shortest = Math.max(literals.shortest, lengths[END_OF_BLOCK]);
        compressed(literals, distances);
    }

    private Huffman tree(int[] lengths, int from, int to) throws BinaryException {
        Huffman tree = Huffman.of(lengths, from, to);
        if (tree == null) {
            throw corrupt();
        }
        return tree;
    }

    private int[] codeLengths(Huffman tree, int count) throws BinaryException {
        int[] lengths = new int[count];
        for (int i = 0; i < count; ) {
            int code = symbol(tree);
            if (code < 16) {
                lengths[i++] = code;
                continue;
            }
            int value = 0;
            int repeat;
            switch (code) {
                case 16 -> {
                    if (i == 0) {
                        throw corrupt();
                    }
                    value = lengths[i - 1];
                    repeat = 3 + take(2);
                }
                case 17 -> repeat = 3 + take(3);
                default -> repeat = 11 + take(7);
            }
            if (i + repeat > count) {
                throw corrupt();
            }
            for (int j = 0; j < repeat; j++) {
                lengths[i++] = value;
            }
        }
        return lengths;
    }

    private int symbol(Huffman tree) throws BinaryException {
        int count = tree.shortest;
        while (true) {
            need(count);
            int entry = tree.entry(bits);
            count = entry & 15;
            if (count <= bitCount) {
                if (count == 0) {
                    throw corrupt();
                }
                bits >>>= count;
                bitCount -= count;
                return entry >> 4;
            }
        }
    }

    /** @param distances null for the fixed code, where distances have five bits */
    private void compressed(Huffman literals, Huffman distances) throws BinaryException {
        while (out.size() <= wanted) {
            int code = symbol(literals);
            if (code < END_OF_BLOCK) {
                out.write(code);
                continue;
            }
            if (code == END_OF_BLOCK) {
                return;
            }
            int length = length(code);
            int distance = distance(distances == null ? Integer.reverse(take(5)) >>> 27 : symbol(distances));
            if (distance > Math.min(out.size(), MAX_WINDOW)) {
                throw corrupt();
            }
            out.repeat(distance, length);
        }
    }

    private int length(int code) throws BinaryException {
        if (code >= MAX_LITERAL_CODES) {
            throw corrupt();
        }
        if (code < 265) {
            return code - 254;
        }
        if (code == 285) {
            return 258;
        }
        int extra = (code - 261) / 4;
        return (4 + (code - 265) % 4 << extra) + 3 + take(extra);
    }

    private int distance(int code) throws BinaryException {
        if (code >= MAX_DISTANCE_CODES) {
            throw corrupt();
        }
        if (code < 4) {
            return code + 1;
        }
        int extra = (code - 2) / 2;
        return (2 + (code & 1) << extra) + 1 + take(extra);
    }

    private static Huffman fixedLiterals() {
        int[] lengths = new int[288];
        for (int i = 0; i < lengths.length; i++) {
            lengths[i] = i < 144 ? 8 : i < 256 ? 9 : i < 280 ? 7 : 8;
        }
        return Huffman.of(lengths, 0, lengths.length);
    }

    /** A decoding table indexed by the next bits; an entry holds a symbol and, in its low four bits, its length. */
    private static final class Huffman {
        private final short[] table;
        private int shortest;

        private Huffman(short[] table, int shortest) {
            this.table = table;
            this.shortest = shortest;
        }

        int entry(int bits) {
            return table[bits & table.length - 1] & 0xFFFF;
        }

        /** @return null when the lengths do not make a code; a lone code of one bit is allowed, as is no code at all */
        static Huffman of(int[] lengths, int from, int to) {
            int[] counts = new int[16];
            int longest = 0;
            int shortest = 0;
            for (int i = from; i < to; i++) {
                int length = lengths[i];
                if (length > 0) {
                    counts[length]++;
                    longest = Math.max(longest, length);
                    shortest = shortest == 0 ? length : Math.min(shortest, length);
                }
            }
            short[] table = new short[1 << longest];
            if (longest == 0) {
                return new Huffman(table, 0);
            }
            int[] next = new int[16];
            int code = 0;
            for (int length = shortest; length <= longest; length++) {
                code <<= 1;
                next[length] = code;
                code += counts[length];
            }
            if (code != 1 << longest && !(code == 1 && longest == 1)) {
                return null;
            }
            for (int i = from; i < to; i++) {
                int length = lengths[i];
                if (length > 0) {
                    int reversed = Integer.reverse(next[length]++) >>> 32 - length;
                    for (int j = reversed; j < table.length; j += 1 << length) {
                        table[j] = (short) (i - from << 4 | length);
                    }
                }
            }
            return new Huffman(table, shortest);
        }
    }
}
