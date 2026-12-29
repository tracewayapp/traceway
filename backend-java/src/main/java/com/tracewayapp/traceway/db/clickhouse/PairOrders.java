package com.tracewayapp.traceway.db.clickhouse;

import com.tracewayapp.traceway.util.TextPairs;
import java.util.Arrays;

/**
 * In which order the pairs of a map are written: that of their keys, and of a key that came twice only the last one. The orders
 * of the last few maps are remembered, since the records of a program have the same keys in the same order.
 */
final class PairOrders {
    private static final int REMEMBERED = 8;

    private final boolean comparesStrings;
    private final Order[] orders = new Order[REMEMBERED];
    private int used;
    private int next;

    /** @param comparesStrings whether the keys are in the order of {@link String#compareTo} rather than in that of their bytes */
    PairOrders(boolean comparesStrings) {
        this.comparesStrings = comparesStrings;
    }

    static final class Order {
        private final boolean comparesStrings;
        private int count;
        private byte[][] texts = new byte[16][];
        private int[] offsets = new int[16];
        private int[] lengths = new int[16];
        private int[] pairs = new int[16];
        /** Of the keys in a dictionary; negative until somebody sets them. */
        private int[] places = new int[16];
        private int written;

        private Order(boolean comparesStrings) {
            this.comparesStrings = comparesStrings;
        }

        /** How many pairs are written. */
        int size() {
            return written;
        }

        /** Which pair is written at {@code position}. */
        int pair(int position) {
            return pairs[position];
        }

        int[] places() {
            return places;
        }

        private boolean isOf(TextPairs map) {
            if (map.count() != count) {
                return false;
            }
            for (int i = 0; i < count; i++) {
                if (map.keyLength(i) != lengths[i]) {
                    return false;
                }
            }
            for (int i = 0; i < count; i++) {
                if (!Arrays.equals(texts[i], offsets[i], offsets[i] + lengths[i],
                        map.keyText(i), map.keyOffset(i), map.keyOffset(i) + lengths[i])) {
                    return false;
                }
            }
            return true;
        }

        private void set(TextPairs map) {
            count = map.count();
            if (count > lengths.length) {
                texts = new byte[2 * count][];
                offsets = new int[2 * count];
                lengths = new int[2 * count];
                pairs = new int[2 * count];
                places = new int[2 * count];
            }
            Integer[] sorted = new Integer[count];
            for (int i = 0; i < count; i++) {
                texts[i] = map.keyText(i);
                offsets[i] = map.keyOffset(i);
                lengths[i] = map.keyLength(i);
                sorted[i] = i;
            }
            Arrays.sort(sorted, this::compareKeys);
            written = 0;
            for (int i = 0; i < count; i++) {
                if (i + 1 == count || compareKeys(sorted[i], sorted[i + 1]) != 0) {
                    pairs[written++] = sorted[i];
                }
            }
            places[0] = -1;
        }

        private int compareKeys(int a, int b) {
            int different = Arrays.mismatch(texts[a], offsets[a], offsets[a] + lengths[a],
                    texts[b], offsets[b], offsets[b] + lengths[b]);
            if (different < 0 || different >= Math.min(lengths[a], lengths[b])) {
                return lengths[a] - lengths[b];
            }
            return rank(texts[a][offsets[a] + different]) - rank(texts[b][offsets[b] + different]);
        }

        /** A character beyond U+FFFF, which starts with f0 to f4, is a pair of surrogates in a string: less than U+E000. */
        private int rank(byte each) {
            int unsigned = each & 0xff;
            return comparesStrings && (unsigned == 0xee || unsigned == 0xef) ? unsigned + 0x10 : unsigned;
        }
    }

    Order of(TextPairs map) {
        for (int i = 0; i < used; i++) {
            if (orders[i].isOf(map)) {
                return orders[i];
            }
        }
        int at = next;
        next = (next + 1) % REMEMBERED;
        used = Math.max(used, at + 1);
        if (orders[at] == null) {
            orders[at] = new Order(comparesStrings);
        }
        orders[at].set(map);
        return orders[at];
    }

    /** Forgets the orders, and with them the documents that the keys are in. */
    void clear() {
        for (int i = 0; i < used; i++) {
            Arrays.fill(orders[i].texts, null);
        }
        used = 0;
        next = 0;
    }
}
