package com.tracewayapp.traceway.symbolication.binary;

/**
 * A finite state entropy table: for each state a symbol, and how to get to the next state.
 *
 * @param bits the logarithm of the table size
 * @param symbols the symbol of each state
 * @param widths how many bits to read for the next state
 * @param bases what to add those bits to
 */
record FseTable(int bits, byte[] symbols, byte[] widths, short[] bases) {
    int symbol(int state) {
        return symbols[state] & 0xFF;
    }

    int next(int state, ReverseBits stream) throws BinaryException {
        return (bases[state] & 0xFFFF) + stream.take(widths[state]);
    }

    /** The table that stays in its only state. */
    static FseTable constant(int symbol) {
        return new FseTable(0, new byte[] {(byte) symbol}, new byte[1], new short[1]);
    }

    /** A table and where the data goes on after it. */
    record Parsed(FseTable table, int end) {}

    /** Reads the description of a table (RFC 8878, 4.1.1). */
    static Parsed read(Bytes data, int offset, int maxSymbol, int maxBits, long origin) throws BinaryException {
        ForwardBits in = new ForwardBits(data, offset, origin);
        in.fill();
        int tableBits = in.take(4) + 5;
        if (tableBits > maxBits) {
            throw in.error("FSE accuracy log too large");
        }
        int[] counts = new int[maxSymbol + 1];
        int remaining = (1 << tableBits) + 1;
        int threshold = 1 << tableBits;
        int width = tableBits + 1;
        int symbol = 0;
        boolean afterZero = false;
        while (remaining > 1 && symbol <= maxSymbol) {
            in.fill();
            if (afterZero) {
                symbol += in.zeroRun();
                if (symbol > maxSymbol) {
                    throw in.error("FSE symbol index overflow");
                }
                afterZero = false;
                continue;
            }
            int spare = 2 * threshold - 1 - remaining;
            int count = in.peek(width - 1);
            if (count < spare) {
                in.take(width - 1);
            } else {
                count = in.take(width);
                if (count >= threshold) {
                    count -= spare;
                }
            }
            count--;
            remaining -= Math.abs(count);
            counts[symbol++] = count;
            afterZero = count == 0;
            while (remaining < threshold) {
                width--;
                threshold >>= 1;
            }
        }
        if (remaining != 1) {
            throw in.error("too many symbols in FSE table");
        }
        return new Parsed(build(counts, tableBits, origin + offset), in.end());
    }

    /** @param counts how many states each symbol has; -1 for less than one */
    static FseTable build(int[] counts, int tableBits, long errorOffset) throws BinaryException {
        int size = 1 << tableBits;
        byte[] symbols = new byte[size];
        int[] next = new int[counts.length];
        int high = size - 1;
        for (int i = 0; i < counts.length; i++) {
            next[i] = Math.abs(counts[i]);
            if (counts[i] < 0) {
                symbols[high--] = (byte) i;
            }
        }
        int position = 0;
        int step = (size >> 1) + (size >> 3) + 3;
        for (int i = 0; i < counts.length; i++) {
            for (int j = 0; j < counts[i]; j++) {
                symbols[position] = (byte) i;
                do {
                    position = position + step & size - 1;
                } while (position > high);
            }
        }
        if (position != 0) {
            throw Zstd.errorAt(errorOffset, "FSE count error");
        }
        byte[] widths = new byte[size];
        short[] bases = new short[size];
        for (int i = 0; i < size; i++) {
            int state = next[symbols[i] & 0xFF]++;
            if (state == 0) {
                throw Zstd.errorAt(errorOffset, "FSE state error");
            }
            int width = tableBits - (31 - Integer.numberOfLeadingZeros(state));
            widths[i] = (byte) width;
            bases[i] = (short) ((state << width) - size);
        }
        return new FseTable(tableBits, symbols, widths, bases);
    }

    /** The bits of a table description, first to last. */
    private static final class ForwardBits {
        private final Bytes data;
        private final long origin;
        private int at;
        private int bits;
        private int count;

        ForwardBits(Bytes data, int at, long origin) {
            this.data = data;
            this.at = at;
            this.origin = origin;
        }

        BinaryException error(String message) {
            return Zstd.errorAt(origin + at, message);
        }

        /** Makes at least 16 bits available. */
        void fill() throws BinaryException {
            while (count < 16) {
                if (at >= data.length()) {
                    throw error(BinaryException.TRUNCATED);
                }
                bits |= data.uint8(at++) << count;
                count += 8;
            }
        }

        int peek(int wanted) {
            return bits & (1 << wanted) - 1;
        }

        int take(int wanted) {
            int value = peek(wanted);
            bits >>>= wanted;
            count -= wanted;
            return value;
        }

        /** How many more symbols have no states: two bits at a time, where three means there is more. */
        int zeroRun() throws BinaryException {
            int run = 0;
            while (peek(2) == 3) {
                run += take(2);
                fill();
            }
            return run + take(2);
        }

        /** Gives back the bytes no bit was used of. */
        int end() {
            return at - count / 8;
        }
    }
}
