package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.util.Slice;
import com.tracewayapp.traceway.util.TextPairs;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.ArrayValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Makes up what exports consist of, the odd values included, and reads what was read in place. */
final class RandomOtlp {
    private RandomOtlp() {}

    static AnyValue text(String value) {
        return AnyValue.newBuilder().setStringValue(value).build();
    }

    static AnyValue integer(long value) {
        return AnyValue.newBuilder().setIntValue(value).build();
    }

    static KeyValue attribute(String key, AnyValue value) {
        return KeyValue.newBuilder().setKey(key).setValue(value).build();
    }

    static AnyValue list(String... items) {
        ArrayValue.Builder list = ArrayValue.newBuilder();
        for (String item : items) {
            list.addValues(text(item));
        }
        return AnyValue.newBuilder().setArrayValue(list).build();
    }

    static final String[] TEXTS = {"", "a", "INFO", "Warn", "grüße", "\ud83d\ude00", "checkout-service", "x".repeat(300),
        "6F9619FF-8B86-D011-B42D-00CF4FC964FF", "ß", "line\nbreak \"quoted\""};
    static final String[] KEYS = {"", "http.method", "code", "session.id", "traceway.debug_ids", "\ue000", "\ud83d\ude00",
        "exception.stacktrace", "user.id", "http.method2"};

    static String pick(Random random, String... from) {
        return from[random.nextInt(from.length)];
    }

    static AnyValue scalar(Random random) {
        return switch (random.nextInt(8)) {
            case 0 -> AnyValue.newBuilder().setIntValue(random.nextLong() >> random.nextInt(64)).build();
            case 1 -> AnyValue.newBuilder().setDoubleValue(random.nextInt(4) == 0 ? Double.NaN : random.nextGaussian() * 1e9)
                    .build();
            case 2 -> AnyValue.newBuilder().setBoolValue(random.nextBoolean()).build();
            case 3 -> AnyValue.getDefaultInstance();
            default -> text(pick(random, TEXTS));
        };
    }

    static ByteString id(Random random, int size) {
        byte[] id = new byte[switch (random.nextInt(6)) {
            case 0 -> 0;
            case 1 -> size / 2;
            default -> size;
        }];
        if (random.nextInt(6) > 0) {
            random.nextBytes(id);
        }
        return ByteString.copyFrom(id);
    }

    static List<KeyValue> attributes(Random random) {
        List<KeyValue> attributes = new ArrayList<>();
        for (int i = random.nextInt(6); i > 0; i--) {
            attributes.add(attribute(pick(random, KEYS), scalar(random)));
        }
        return attributes;
    }

    static String hex(Slice id) {
        return HexFormat.of().formatHex(id.bytes(), id.offset(), id.offset() + id.length());
    }

    static Map<String, String> map(TextPairs pairs) {
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i < pairs.count(); i++) {
            map.put(new String(pairs.keyText(i), pairs.keyOffset(i), pairs.keyLength(i), StandardCharsets.UTF_8),
                    new String(pairs.valueText(i), pairs.valueOffset(i), pairs.valueLength(i), StandardCharsets.UTF_8));
        }
        return map;
    }
}
