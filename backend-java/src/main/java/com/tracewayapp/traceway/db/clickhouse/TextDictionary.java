package com.tracewayapp.traceway.db.clickhouse;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;

/** The different texts of a column in the order they first came, each once. */
final class TextDictionary {
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long FACTOR = 0x9E3779B97F4A7C15L;
    /** Senders choose the texts, and must not know which ones fall into the same slot. */
    private static final long SEED = ThreadLocalRandom.current().nextLong() | 1;

    private final NativeOutput texts = new NativeOutput(256);
    /** The texts again, without their lengths, to compare with. */
    private byte[] known = new byte[256];
    private int[] ends = new int[16];
    private int[] hashes = new int[16];
    /** The place of a text plus one, 0 for a free slot. */
    private int[] slots = new int[32];
    private int count;

    int count() {
        return count;
    }

    void clear() {
        Arrays.fill(slots, 0);
        texts.clear();
        count = 0;
    }

    NativeOutput texts() {
        return texts;
    }

    /** The place of the text, which is added when it is new. */
    int place(byte[] from, int offset, int length) {
        int hash = hash(from, offset, length);
        int slot = hash & slots.length - 1;
        while (slots[slot] != 0) {
            int place = slots[slot] - 1;
            if (hashes[place] == hash && isAt(place, from, offset, length)) {
                return place;
            }
            slot = slot + 1 & slots.length - 1;
        }
        slots[slot] = count + 1;
        add(hash, from, offset, length);
        return count - 1;
    }

    private boolean isAt(int place, byte[] from, int offset, int length) {
        return Arrays.equals(known, place == 0 ? 0 : ends[place - 1], ends[place], from, offset, offset + length);
    }

    private void add(int hash, byte[] from, int offset, int length) {
        int start = count == 0 ? 0 : ends[count - 1];
        if (count == ends.length) {
            ends = Arrays.copyOf(ends, 2 * count);
            hashes = Arrays.copyOf(hashes, 2 * count);
        }
        if (known.length - start < length) {
            known = Arrays.copyOf(known, Math.max(Math.addExact(start, length), 2 * known.length));
        }
        System.arraycopy(from, offset, known, start, length);
        ends[count] = start + length;
        hashes[count] = hash;
        texts.text(from, offset, length);
        count++;
        if (2 * count > slots.length) {
            grow();
        }
    }

    private void grow() {
        slots = new int[2 * slots.length];
        for (int place = 0; place < count; place++) {
            int slot = hashes[place] & slots.length - 1;
            while (slots[slot] != 0) {
                slot = slot + 1 & slots.length - 1;
            }
            slots[slot] = place + 1;
        }
    }

    private static int hash(byte[] from, int offset, int length) {
        long hash = SEED ^ length;
        int end = offset + length;
        int i = offset;
        for (; end - i >= Long.BYTES; i += Long.BYTES) {
            hash = mix(hash ^ (long) LONG.get(from, i));
        }
        long rest = 0;
        for (; i < end; i++) {
            rest = rest << 8 | from[i] & 0xff;
        }
        hash = mix(hash ^ rest);
        return (int) hash;
    }

    private static long mix(long value) {
        long mixed = value * FACTOR;
        return mixed ^ mixed >>> 32;
    }
}
