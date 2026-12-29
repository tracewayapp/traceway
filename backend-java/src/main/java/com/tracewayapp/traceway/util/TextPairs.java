package com.tracewayapp.traceway.util;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The keys and values of one map as they were sent, in their order and with those that came twice: pieces of the document they
 * were read from, or texts of their own. It can be filled again for another map.
 */
public final class TextPairs {
    private static final int KEY = 0;
    private static final int VALUE = 1;

    /** A key and a value for each pair. */
    private byte[][] texts;
    private int[] offsets;
    private int[] lengths;
    private int count;

    public TextPairs() {
        this(16);
    }

    /** @param pairs that there is room for from the start */
    public TextPairs(int pairs) {
        texts = new byte[2 * pairs][];
        offsets = new int[2 * pairs];
        lengths = new int[2 * pairs];
    }

    public void clear() {
        count = 0;
    }

    public void add(byte[] document, int keyOffset, int keyLength, int valueOffset, int valueLength) {
        add(document, keyOffset, keyLength, document, valueOffset, valueLength);
    }

    public void add(byte[] key, byte[] value) {
        add(key, 0, key.length, value, 0, value.length);
    }

    public void add(byte[] document, int keyOffset, int keyLength, String value) {
        byte[] text = value.getBytes(StandardCharsets.UTF_8);
        add(document, keyOffset, keyLength, text, 0, text.length);
    }

    private void add(byte[] keyText, int keyOffset, int keyLength, byte[] value, int valueOffset, int valueLength) {
        int at = 2 * count;
        if (at == offsets.length) {
            int more = Math.max(2 * at, 8);
            texts = Arrays.copyOf(texts, more);
            offsets = Arrays.copyOf(offsets, more);
            lengths = Arrays.copyOf(lengths, more);
        }
        texts[at] = keyText;
        offsets[at] = keyOffset;
        lengths[at] = keyLength;
        texts[at + VALUE] = value;
        offsets[at + VALUE] = valueOffset;
        lengths[at + VALUE] = valueLength;
        count++;
    }

    public int count() {
        return count;
    }

    public String key(int pair) {
        return new String(keyText(pair), keyOffset(pair), keyLength(pair), StandardCharsets.UTF_8);
    }

    public String value(int pair) {
        return new String(valueText(pair), valueOffset(pair), valueLength(pair), StandardCharsets.UTF_8);
    }

    public byte[] keyText(int pair) {
        return texts[2 * pair + KEY];
    }

    public int keyOffset(int pair) {
        return offsets[2 * pair + KEY];
    }

    public int keyLength(int pair) {
        return lengths[2 * pair + KEY];
    }

    public byte[] valueText(int pair) {
        return texts[2 * pair + VALUE];
    }

    public int valueOffset(int pair) {
        return offsets[2 * pair + VALUE];
    }

    public int valueLength(int pair) {
        return lengths[2 * pair + VALUE];
    }
}
