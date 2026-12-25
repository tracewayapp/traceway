package com.tracewayapp.traceway.query.logql;

import com.tracewayapp.traceway.query.text.QueryDuration;
import com.tracewayapp.traceway.util.FloatText;
import com.tracewayapp.traceway.util.Strings;
import java.util.Locale;

/** What the number of a label or a filter measures, and how it is read. */
enum Units {
    NUMBER {
        @Override
        double parse(String text) {
            return FloatText.parse(text);
        }
    },
    /** In seconds. */
    DURATION {
        @Override
        double parse(String text) {
            return QueryDuration.seconds(duration(text));
        }
    },
    BYTES {
        @Override
        double parse(String text) {
            return bytes(text);
        }
    };

    private static final String PREFIXES = "kmgtpe";

    /** Throws an exception whose message is Go's error text. */
    abstract double parse(String text);

    double convert(String label) {
        return parse(Strings.trimSpace(label));
    }

    /** Nanoseconds of a duration as Go writes one (1.5s, 300ms) or as Prometheus does (1d, 2w). */
    static long duration(String text) {
        Long go = QueryDuration.tryParse(text);
        return go != null ? go : QueryDuration.parsePrometheus(text);
    }

    /** {@code humanize.ParseBytes}: {@code 10KB} is 10,000 and {@code 10KiB} is 10,240. */
    private static double bytes(String text) {
        int end = 0;
        while (end < text.length() && (Character.isDigit(text.charAt(end)) || ".,".indexOf(text.charAt(end)) >= 0)) {
            end++;
        }
        double number = FloatText.parse(text.substring(0, end).replace(",", ""));
        String unit = Strings.trimSpace(text.substring(end)).toLowerCase(Locale.ROOT);
        double size = number * factor(unit);
        if (size >= 0x1p64) {
            throw new IllegalArgumentException("too large: " + text);
        }
        return Math.floor(size);
    }

    private static double factor(String unit) {
        if (unit.isEmpty() || unit.equals("b")) {
            return 1;
        }
        int power = PREFIXES.indexOf(unit.charAt(0)) + 1;
        double factor = switch (unit.substring(1)) {
            case "", "b" -> Math.pow(1000, power);
            case "i", "ib" -> Math.pow(1024, power);
            default -> 0;
        };
        if (power == 0 || factor == 0) {
            throw new IllegalArgumentException("unhandled size name: " + unit);
        }
        return factor;
    }
}
