package com.tracewayapp.traceway.services.ingest.otlp;

import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.FIXED64;
import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.LENGTH;
import static com.tracewayapp.traceway.services.ingest.otlp.WireReader.VARINT;

import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.util.FloatText;
import com.tracewayapp.traceway.util.Slice;
import com.tracewayapp.traceway.util.TextPairs;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Reads the attributes of a record in place, as {@link Attributes#scalars} and {@link AttributeText#normalize} have them. Those
 * that mean more than text end it with {@link WireReader#unusual}.
 */
final class WireAttributes {
    /** What a value is, by its field in {@code AnyValue}. */
    static final int NOTHING = 0;
    static final int TEXT = 1;
    static final int FLAG = 2;
    static final int INTEGER = 3;
    static final int DECIMAL = 4;

    private static final int UNUSUAL = -1;
    private static final int SESSION_ID = -2;
    private static final int DEBUG_IDS = -3;
    private static final byte[] STACK_TRACE = ExceptionAttributes.STACK_TRACE.getBytes(StandardCharsets.US_ASCII);

    private final WireReader in;
    private final WireKeys keys;
    private final Slice key = new Slice();
    private final Slice text = new Slice();
    private int type;
    private long number;
    private boolean isCanonical = true;

    /** @param keys those the caller asks for, on top of {@link #keys} */
    WireAttributes(WireReader in, WireKeys keys) {
        this.in = in;
        this.keys = keys;
    }

    /** @param unusual the keys of attributes that mean more than text */
    static WireKeys keys(String... unusual) {
        return new WireKeys().with(SESSION_ID, AttributeText.SESSION_ID).with(DEBUG_IDS, AttributeText.DEBUG_IDS)
                .with(UNUSUAL, unusual);
    }

    /**
     * Reads the key and the value of one attribute, whose field was just seen, and adds it.
     *
     * @return the number of the key in the {@link WireKeys}
     */
    int readInto(TextPairs target) {
        int outer = in.enter();
        key.clear();
        text.clear();
        type = NOTHING;
        boolean hasKey = false;
        boolean hasValue = false;
        while (in.hasMore()) {
            switch (in.tag()) {
                case 1 << 3 | LENGTH -> {
                    in.text(key);
                    isCanonical &= !hasKey && !hasValue && key.length() > 0;
                    hasKey = true;
                }
                case 2 << 3 | LENGTH -> {
                    if (hasValue) {
                        throw WireReader.unusual();
                    }
                    hasValue = true;
                    readValue();
                }
                default -> throw WireReader.unusual();
            }
        }
        in.leave(outer);
        int known = keys.numberOf(key);
        if (known == UNUSUAL) {
            throw WireReader.unusual();
        }
        if (type != NOTHING && known != DEBUG_IDS) {
            add(target, known == SESSION_ID);
        }
        return known;
    }

    private void readValue() {
        int outer = in.enter();
        if (in.hasMore()) {
            switch (in.tag()) {
                case TEXT << 3 | LENGTH -> in.text(text);
                case FLAG << 3 | VARINT -> {
                    number = in.varint();
                    isCanonical &= number >> 1 == 0;
                }
                case INTEGER << 3 | VARINT -> number = in.varint();
                case DECIMAL << 3 | FIXED64 -> number = in.fixed64();
                default -> throw WireReader.unusual();
            }
            type = in.lastTag() >> 3;
            if (in.hasMore()) {
                throw WireReader.unusual();
            }
        }
        in.leave(outer);
    }

    private void add(TextPairs target, boolean isSessionId) {
        if (type == TEXT && !isSessionId) {
            target.add(in.bytes(), key.offset(), key.length(), text.offset(), text.length());
            return;
        }
        String value = switch (type) {
            case TEXT -> text.toString();
            case FLAG -> Boolean.toString(number != 0);
            case INTEGER -> Long.toString(number);
            default -> FloatText.g(Double.longBitsToDouble(number));
        };
        target.add(key.bytes(), key.offset(), key.length(), isSessionId ? AttributeText.canonicalSessionId(value) : value);
    }

    /** The key of the attribute that was read last. */
    Slice key() {
        return key;
    }

    /** What its value is. */
    int type() {
        return type;
    }

    /** Its value when that is a text. */
    Slice text() {
        return text;
    }

    /** Its value when that is an integer. */
    long number() {
        return number;
    }

    /** Whether the protobuf library would write the attributes since the last call with the same bytes. */
    boolean wereCanonical() {
        boolean were = isCanonical;
        isCanonical = true;
        return were;
    }

    static boolean haveStackTrace(TextPairs attributes) {
        for (int i = 0; i < attributes.count(); i++) {
            int offset = attributes.keyOffset(i);
            if (Arrays.equals(STACK_TRACE, 0, STACK_TRACE.length, attributes.keyText(i), offset, offset
                    + attributes.keyLength(i))) {
                return true;
            }
        }
        return false;
    }
}
