package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.util.TextPairs;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/** Makes up texts and maps, as many different ones as wanted. */
final class RandomTexts {
    private final Random random;

    RandomTexts(Random random) {
        this.random = random;
    }

    String text(int different) {
        int number = random.nextInt(different);
        return switch (number % 5) {
            case 0 -> "";
            case 1 -> "\ue000" + number;
            case 2 -> "\ud83d\ude00" + number;
            case 3 -> "<a href=\"\\\">\u2028&\u2029\u20ac\t\u0001" + number;
            default -> "text-" + number + "-".repeat(number % 40);
        };
    }

    Map<String, String> map(int different) {
        if (random.nextInt(5) == 0) {
            return null;
        }
        Map<String, String> map = new HashMap<>();
        for (int i = random.nextInt(20); i > 0; i--) {
            map.put(text(different), text(1000));
        }
        return map;
    }

    /** Every pair in some order, some of them twice with another value before. */
    void fill(TextPairs pairs, Map<String, String> map) {
        pairs.clear();
        for (Map.Entry<String, String> entry : map.entrySet()) {
            byte[] key = entry.getKey().getBytes(StandardCharsets.UTF_8);
            if (random.nextInt(10) == 0) {
                pairs.add(key, 0, key.length, "replaced");
            }
            pairs.add(key, 0, key.length, entry.getValue());
        }
    }
}
