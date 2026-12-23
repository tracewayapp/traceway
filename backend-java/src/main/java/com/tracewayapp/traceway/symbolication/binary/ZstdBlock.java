package com.tracewayapp.traceway.symbolication.binary;

import java.util.Arrays;

/** Decompresses the compressed blocks of one Zstandard frame, which can reuse each other's tables and offsets. */
final class ZstdBlock {
    private static final int MAX_BLOCK = 128 << 10;
    private static final int MAX_HUFFMAN_BITS = 11;

    /** What the codes of a sequence stand for: a base value and how many bits to add to it. */
    private enum Code {
        LITERAL_LENGTH(9, 6, 35,
                new int[] {4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1, 1,
                    -1, -1, -1, -1}),
        OFFSET(8, 5, 31,
                new int[] {1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1}),
        MATCH_LENGTH(9, 6, 52,
                new int[] {1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
                    1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1});

        private static final int[] LITERAL_WIDTHS = {1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
        private static final int[] MATCH_WIDTHS =
                {1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};

        private final int maxBits;
        private final int maxSymbol;
        private final FseTable predefined;
        private final int[] bases;
        private final int[] widths;

        Code(int maxBits, int predefinedBits, int maxSymbol, int[] predefined) {
            this.maxBits = maxBits;
            this.maxSymbol = maxSymbol;
            try {
                this.predefined = FseTable.build(predefined, predefinedBits, 0);
            } catch (BinaryException e) {
                throw new ExceptionInInitializerError(e);
            }
            bases = new int[maxSymbol + 1];
            widths = new int[maxSymbol + 1];
        }

        static {
            LITERAL_LENGTH.assign(0, 16, LITERAL_WIDTHS);
            MATCH_LENGTH.assign(3, 32, MATCH_WIDTHS);
            for (int i = 0; i <= OFFSET.maxSymbol; i++) {
                // Values up to 3 name an earlier offset, the others are the offset plus 3.
                OFFSET.bases[i] = (1 << i) - (i >= 2 ? 3 : 0);
                OFFSET.widths[i] = i;
            }
        }

        /** The first codes stand for one value each, the others for a range as wide as their extra bits allow. */
        private void assign(int first, int direct, int[] ranges) {
            int base = first;
            for (int i = 0; i <= maxSymbol; i++) {
                int width = i < direct ? 0 : ranges[i - direct];
                bases[i] = base;
                widths[i] = width;
                base += 1 << width;
            }
        }

        int value(FseTable table, int state, ReverseBits stream) throws BinaryException {
            int symbol = table.symbol(state);
            return bases[symbol] + stream.take(widths[symbol]);
        }

        String overflow() {
            return this == OFFSET ? "FSE offset symbol overflow" : "FSE baseline symbol overflow";
        }
    }

    private final OutputBuffer out;
    private final int frameStart;
    private final int windowSize;

    private final FseTable[] tables = new FseTable[Code.values().length];
    private final short[] huffman = new short[1 << MAX_HUFFMAN_BITS];
    private int huffmanBits;
    private int offset1 = 1;
    private int offset2 = 4;
    private int offset3 = 8;

    private final byte[] literals = new byte[MAX_BLOCK];
    private int literalCount;
    private Bytes data;
    private long origin;

    ZstdBlock(OutputBuffer out, int frameStart, int windowSize) {
        this.out = out;
        this.frameStart = frameStart;
        this.windowSize = windowSize;
    }

    void decompress(Bytes block, long blockOrigin) throws BinaryException {
        data = block;
        origin = blockOrigin;
        sequences(literals());
    }

    private BinaryException error(int offset, String message) {
        return Zstd.errorAt(origin + offset, message);
    }

    private void need(int offset, int count) throws BinaryException {
        if (data.length() - offset < count) {
            throw error(offset, BinaryException.TRUNCATED);
        }
    }

    // ---- literals -------------------------------------------------------------------------------------------

    /** @return where the sequences start */
    private int literals() throws BinaryException {
        need(0, 1);
        int header = data.uint8(0);
        return (header & 3) < 2 ? plainLiterals(header) : huffmanLiterals(header);
    }

    private int plainLiterals(int header) throws BinaryException {
        int at = 1;
        int size;
        switch (header >> 2 & 3) {
            case 1 -> {
                need(at, 1);
                size = header >> 4 | data.uint8(at) << 4;
                at++;
            }
            case 3 -> {
                need(at, 2);
                size = header >> 4 | data.uint16(at) << 4;
                at += 2;
            }
            default -> size = header >> 3;
        }
        checkLiteralSize(at, size);
        literalCount = size;
        if ((header & 3) == 0) {
            if (at + size > data.length()) {
                throw error(at, "raw literal size too large");
            }
            System.arraycopy(data.array(), data.arrayOffset() + at, literals, 0, size);
            return at + size;
        }
        if (at >= data.length()) {
            throw error(at, "RLE literal missing");
        }
        Arrays.fill(literals, 0, size, (byte) data.uint8(at));
        return at + 1;
    }

    private void checkLiteralSize(int at, int size) throws BinaryException {
        if (size > MAX_BLOCK) {
            throw error(at, "literal size too large");
        }
    }

    private int huffmanLiterals(int header) throws BinaryException {
        int format = header >> 2 & 3;
        int sizeBytes = format < 2 ? 2 : format + 1;
        need(1, sizeBytes);
        long sizes = header >> 4;
        for (int i = 0; i < sizeBytes; i++) {
            sizes |= (long) data.uint8(1 + i) << 4 + 8 * i;
        }
        int sizeBits = (4 + 8 * sizeBytes) / 2;
        int size = (int) sizes & (1 << sizeBits) - 1;
        int compressed = (int) (sizes >> sizeBits);
        int at = 1 + sizeBytes;
        checkLiteralSize(at, size);
        int end = at + compressed;
        if (end > data.length()) {
            throw error(at, BinaryException.TRUNCATED);
        }
        if ((header & 3) == 2) {
            int streams = huffmanTable(at);
            if (streams > end) {
                throw error(at, "Huffman table too big");
            }
            at = streams;
        } else if (huffmanBits == 0) {
            throw error(at, "missing literals Huffman tree");
        }
        if (format == 0) {
            // A stream may read bits before its start: the table ignores the ones it does not need.
            ReverseBits stream = new ReverseBits(data, end - 1, at - 2, origin);
            for (int i = 0; i < size; i++) {
                literals[i] = (byte) stream.literal(huffman, huffmanBits);
            }
        } else {
            fourStreams(at, end, size);
        }
        literalCount = size;
        return end;
    }

    private void fourStreams(int jumpTable, int end, int size) throws BinaryException {
        need(jumpTable, 6);
        if (end - jumpTable < 6) {
            throw error(jumpTable, "total streams size too small for jump table");
        }
        int streamSize = (size + 3) / 4;
        if (size < streamSize * 3) {
            throw error(jumpTable, "regenerated size too small to decode streams");
        }
        int at = jumpTable + 6;
        int[] ends = new int[5];
        ends[0] = at;
        for (int i = 0; i < 3; i++) {
            ends[i + 1] = ends[i] + data.uint16(jumpTable + 2 * i);
        }
        if (ends[3] > end) {
            throw error(at, BinaryException.TRUNCATED);
        }
        ends[4] = end;
        ReverseBits[] streams = new ReverseBits[4];
        for (int i = 0; i < 4; i++) {
            streams[i] = new ReverseBits(data, ends[i + 1] - 1, ends[i] - 2, origin);
        }
        for (int i = 0; i < streamSize; i++) {
            for (int j = 0; j < 4; j++) {
                int target = i + j * streamSize;
                if (target < size) {
                    literals[target] = (byte) streams[j].literal(huffman, huffmanBits);
                }
            }
        }
    }

    /** Reads the weights of the Huffman code of the literals. @return where the streams start */
    private int huffmanTable(int offset) throws BinaryException {
        need(offset, 1);
        int header = data.uint8(offset);
        int at = offset + 1;
        int[] weights = new int[256];
        int count;
        if (header < 128) {
            count = compressedWeights(at, header, weights);
            at += header;
        } else {
            count = header - 127;
            if (at + (count + 1) / 2 >= data.length()) {
                throw new BinaryException(BinaryException.TRUNCATED);
            }
            for (int i = 0; i < count; i += 2) {
                int pair = data.uint8(at++);
                weights[i] = pair >> 4;
                weights[i + 1] = pair & 0xF;
            }
        }
        buildHuffman(at, weights, count);
        return at;
    }

    private int compressedWeights(int at, int size, int[] weights) throws BinaryException {
        FseTable.Parsed parsed = FseTable.read(data, at, 255, 6, origin);
        need(at, size);
        FseTable table = parsed.table();
        ReverseBits stream = new ReverseBits(data, at + size - 1, parsed.end(), origin);
        int state = stream.take(table.bits());
        int other = stream.take(table.bits());
        int count = 0;
        // Two states take turns on one stream.
        while (stream.fetch(table.widths()[state])) {
            int next = table.next(state, stream);
            if (count >= 255) {
                throw stream.error("Huffman count overflow");
            }
            weights[count++] = table.symbol(state);
            state = other;
            other = next;
        }
        if (count >= 254) {
            throw stream.error("Huffman count overflow");
        }
        weights[count] = table.symbol(state);
        weights[count + 1] = table.symbol(other);
        return count + 2;
    }

    private void buildHuffman(int at, int[] weights, int count) throws BinaryException {
        int[] marks = new int[13];
        int sum = 0;
        for (int i = 0; i < count; i++) {
            if (weights[i] > 12) {
                throw error(at, "Huffman weight overflow");
            }
            marks[weights[i]]++;
            sum += 1 << weights[i] >> 1;
        }
        int tableBits = 32 - Integer.numberOfLeadingZeros(sum);
        // The last weight is left out: it makes the sum a power of two.
        int left = (1 << tableBits) - sum;
        if (sum == 0 || tableBits > MAX_HUFFMAN_BITS || Integer.bitCount(left) != 1) {
            throw error(at, "bad Huffman weights");
        }
        if (count >= 256) {
            throw error(at, "Huffman weight overflow");
        }
        int last = 32 - Integer.numberOfLeadingZeros(left);
        weights[count] = last;
        marks[last]++;
        if (marks[1] < 2 || marks[1] % 2 != 0) {
            throw error(at, "bad Huffman weights");
        }
        int next = 0;
        for (int i = 0; i < tableBits; i++) {
            int start = next;
            next += marks[i + 1] << i;
            marks[i + 1] = start;
        }
        for (int i = 0; i <= count; i++) {
            int weight = weights[i];
            if (weight > 0) {
                int length = 1 << weight - 1;
                Arrays.fill(huffman, marks[weight], marks[weight] + length,
                        (short) (i << 8 | tableBits + 1 - weight));
                marks[weight] += length;
            }
        }
        huffmanBits = tableBits;
    }

    // ---- sequences ------------------------------------------------------------------------------------------

    private void sequences(int offset) throws BinaryException {
        need(offset, 1);
        int count = data.uint8(offset);
        int at = offset + 1;
        if (count == 0) {
            if (at < data.length()) {
                throw error(at, "extraneous data after no sequences");
            }
            out.write(literals, 0, literalCount);
            return;
        }
        if (count == 255) {
            need(at, 2);
            count = data.uint16(at) + 0x7F00;
            at += 2;
        } else if (count >= 128) {
            need(at, 1);
            count = (count - 128 << 8) + data.uint8(at);
            at++;
        }
        need(at, 1);
        int modes = data.uint8(at);
        if ((modes & 3) != 0) {
            throw error(at, "invalid symbol compression mode");
        }
        at++;
        for (Code code : Code.values()) {
            at = table(code, modes >> 6 - 2 * code.ordinal() & 3, at);
        }
        execute(at, count);
    }

    /** @return where the next table starts */
    private int table(Code code, int mode, int offset) throws BinaryException {
        FseTable table;
        int end = offset;
        switch (mode) {
            case 0 -> table = code.predefined;
            case 1 -> {
                need(offset, 1);
                end = offset + 1;
                table = FseTable.constant(data.uint8(offset));
                if (table.symbol(0) > code.maxSymbol) {
                    throw error(end, code.overflow());
                }
            }
            case 2 -> {
                FseTable.Parsed parsed = FseTable.read(data, offset, code.maxSymbol, code.maxBits, origin);
                table = parsed.table();
                end = parsed.end();
            }
            default -> {
                table = tables[code.ordinal()];
                if (table == null) {
                    throw error(offset, "missing repeat sequence FSE table");
                }
            }
        }
        tables[code.ordinal()] = table;
        return end;
    }

    private void execute(int start, int count) throws BinaryException {
        FseTable literalTable = tables[Code.LITERAL_LENGTH.ordinal()];
        FseTable offsetTable = tables[Code.OFFSET.ordinal()];
        FseTable matchTable = tables[Code.MATCH_LENGTH.ordinal()];
        ReverseBits stream = new ReverseBits(data, data.length() - 1, start, origin);
        int literalState = stream.take(literalTable.bits());
        int offsetState = stream.take(offsetTable.bits());
        int matchState = stream.take(matchTable.bits());

        int blockStart = out.size();
        int used = 0;
        for (int i = 0; i < count; i++) {
            if (out.size() - blockStart + literalCount - used > MAX_BLOCK) {
                throw stream.error("uncompressed size too big");
            }
            int offsetCode = offsetTable.symbol(offsetState);
            int offset = Code.OFFSET.value(offsetTable, offsetState, stream);
            int match = Code.MATCH_LENGTH.value(matchTable, matchState, stream);
            int literal = Code.LITERAL_LENGTH.value(literalTable, literalState, stream);
            offset = offsetCode > 1 ? newOffset(offset) : repeatedOffset(literal == 0 ? offset + 1 : offset);
            if (i + 1 < count) {
                literalState = literalTable.next(literalState, stream);
                matchState = matchTable.next(matchState, stream);
                offsetState = offsetTable.next(offsetState, stream);
            }
            if (literal > literalCount - used) {
                throw stream.error("literal byte overflow");
            }
            out.write(literals, used, literal);
            used += literal;
            copyMatch(stream, offset, match, blockStart);
        }
        out.write(literals, used, literalCount - used);
        if (!stream.isEmpty()) {
            throw error(start, "extraneous data after sequences");
        }
    }

    private int newOffset(int offset) {
        offset3 = offset2;
        offset2 = offset1;
        offset1 = offset;
        return offset;
    }

    private int repeatedOffset(int which) {
        switch (which) {
            case 2 -> {
                int offset = offset2;
                offset2 = offset1;
                offset1 = offset;
            }
            case 3 -> newOffset(offset3);
            case 4 -> newOffset(offset1 - 1);
            default -> { }
        }
        return offset1;
    }

    /** Offsets are unsigned and can point at most a window back from the start of the block. */
    private void copyMatch(ReverseBits stream, int offset, int length, int blockStart) throws BinaryException {
        if (offset == 0) {
            throw stream.error("invalid zero offset");
        }
        int reach = out.size() - blockStart + Math.min(blockStart - frameStart, windowSize);
        if (Integer.compareUnsigned(offset, reach) > 0) {
            throw stream.error("offset past window");
        }
        out.repeat(offset, length);
    }
}
