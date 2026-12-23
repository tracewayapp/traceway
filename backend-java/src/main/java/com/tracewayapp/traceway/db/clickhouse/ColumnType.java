package com.tracewayapp.traceway.db.clickhouse;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A ClickHouse column type and how its values look in the RowBinary format.
 *
 * <p>In Java a value is a {@code Long} ({@code BigInteger} above {@code Long.MAX_VALUE}), {@code Double}, {@code byte[]} for a
 * string, {@code UUID}, {@code Instant}, {@code List} for an array or a tuple, or a {@code Map} with text keys and values in
 * the order they are stored; null for NULL. An array of Int64 or Float64 reads as {@code long[]} or {@code double[]}, since a
 * read of samples holds millions of them.
 */
public abstract class ColumnType {
    private static final Map<String, ColumnType> PARSED = new ConcurrentHashMap<>();
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long[] TICK_NANOS = {NANOS_PER_SECOND, 100_000_000, 10_000_000, 1_000_000, 100_000, 10_000, 1_000, 100, 10, 1};

    abstract Object read(RowBinaryInput in) throws IOException;

    abstract void write(RowBinaryOutput out, Object value);

    static boolean isSupported(String name) {
        try {
            of(name);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static ColumnType of(String name) {
        ColumnType known = PARSED.get(name);
        if (known == null) {
            known = parse(name);
            PARSED.put(name, known);
        }
        return known;
    }

    private static ColumnType parse(String name) {
        int open = name.indexOf('(');
        String base = open < 0 ? name : name.substring(0, open);
        List<String> args = open < 0 ? List.of() : arguments(name.substring(open + 1, name.length() - 1));
        return switch (base) {
            case "String" -> new Text();
            case "FixedString" -> new FixedText(Integer.parseInt(args.getFirst()));
            case "LowCardinality" -> of(args.getFirst());
            case "SimpleAggregateFunction" -> of(args.getLast());
            case "Nullable" -> new Nullable(of(args.getFirst()));
            case "UInt8", "Bool" -> new Whole(1, false);
            case "UInt16" -> new Whole(2, false);
            case "UInt32" -> new Whole(4, false);
            case "UInt64" -> new Whole(8, false);
            case "Int8" -> new Whole(1, true);
            case "Int16" -> new Whole(2, true);
            case "Int32" -> new Whole(4, true);
            case "Int64" -> new Whole(8, true);
            case "Float32" -> new Single();
            case "Float64" -> new Decimal();
            case "UUID" -> new Id();
            case "Date" -> new Day(new Whole(2, false));
            case "Date32" -> new Day(new Whole(4, true));
            case "DateTime" -> new Time();
            case "DateTime64" -> new FineTime(TICK_NANOS[Integer.parseInt(args.getFirst())]);
            case "Array" -> switch (args.getFirst()) {
                case "Int64" -> new Wholes();
                case "Float64" -> new Decimals();
                default -> new Items(of(args.getFirst()));
            };
            case "Tuple" -> new Record(args.stream().map(ColumnType::elementType).map(ColumnType::of).toList());
            case "Map" -> new Entries(of(args.getFirst()), of(args.getLast()));
            default -> throw new IllegalArgumentException("ClickHouse type " + name + " is not supported");
        };
    }

    /** Splits at the commas outside parentheses and quotes. */
    private static List<String> arguments(String text) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\'') {
                quoted = !quoted;
            } else if (!quoted && c == '(') {
                depth++;
            } else if (!quoted && c == ')') {
                depth--;
            } else if (!quoted && depth == 0 && c == ',') {
                parts.add(text.substring(start, i).trim());
                start = i + 1;
            }
        }
        parts.add(text.substring(start).trim());
        return parts;
    }

    /** The type of a tuple element, which may have a name in front. */
    private static String elementType(String element) {
        int space = element.indexOf(' ');
        int open = element.indexOf('(');
        return space < 0 || (open >= 0 && open < space) ? element : element.substring(space + 1);
    }

    private static final byte[] EMPTY = {};

    /** A missing text is stored as an empty one, as Go's empty string is. */
    private static byte[] utf8(Object value) {
        if (value == null) {
            return EMPTY;
        }
        return value instanceof byte[] bytes ? bytes : value.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String text(Object value) {
        return value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(value);
    }

    private static final class Text extends ColumnType {
        @Override
        Object read(RowBinaryInput in) throws IOException {
            return in.bytes(in.length());
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            byte[] bytes = utf8(value);
            out.length(bytes.length);
            out.bytes(bytes);
        }
    }

    private static final class FixedText extends ColumnType {
        private final int size;

        FixedText(int size) {
            this.size = size;
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return in.bytes(size);
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            out.bytes(Arrays.copyOf(utf8(value), size));
        }
    }

    private static final class Nullable extends ColumnType {
        private final ColumnType type;

        Nullable(ColumnType type) {
            this.type = type;
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return in.littleEndian(1) == 0 ? type.read(in) : null;
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            out.littleEndian(value == null ? 1 : 0, 1);
            if (value != null) {
                type.write(out, value);
            }
        }
    }

    /** Like the Go driver, a number that is too large for its column keeps its low bytes. */
    private static final class Whole extends ColumnType {
        private final int size;
        private final boolean signed;

        Whole(int size, boolean signed) {
            this.size = size;
            this.signed = signed;
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            long value = in.littleEndian(size);
            if (signed) {
                int unused = 64 - size * 8;
                return value << unused >> unused;
            }
            return value >= 0 ? (Object) value : new BigInteger(Long.toUnsignedString(value));
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            out.littleEndian(value instanceof Boolean flag ? (flag ? 1 : 0) : ((Number) value).longValue(), size);
        }
    }

    private static final class Single extends ColumnType {
        @Override
        Object read(RowBinaryInput in) throws IOException {
            return (double) Float.intBitsToFloat((int) in.littleEndian(4));
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            out.littleEndian(Float.floatToRawIntBits(((Number) value).floatValue()), 4);
        }
    }

    private static final class Decimal extends ColumnType {
        @Override
        Object read(RowBinaryInput in) throws IOException {
            return Double.longBitsToDouble(in.littleEndian(8));
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            out.littleEndian(Double.doubleToRawLongBits(((Number) value).doubleValue()), 8);
        }
    }

    private static final class Id extends ColumnType {
        @Override
        Object read(RowBinaryInput in) throws IOException {
            return new UUID(in.littleEndian(8), in.littleEndian(8));
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            UUID id = (UUID) value;
            out.littleEndian(id.getMostSignificantBits(), 8);
            out.littleEndian(id.getLeastSignificantBits(), 8);
        }
    }

    private static final class Day extends ColumnType {
        private final Whole days;

        Day(Whole days) {
            this.days = days;
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return LocalDate.ofEpochDay((Long) days.read(in)).atStartOfDay(ZoneOffset.UTC).toInstant();
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            days.write(out, ((Instant) value).atOffset(ZoneOffset.UTC).toLocalDate().toEpochDay());
        }
    }

    private static final class Time extends ColumnType {
        @Override
        Object read(RowBinaryInput in) throws IOException {
            return Instant.ofEpochSecond(in.littleEndian(4));
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            Instant time = (Instant) value;
            out.littleEndian(isUnset(time) ? 0 : time.getEpochSecond(), 4);
        }
    }

    private static final class FineTime extends ColumnType {
        private final long tick;

        FineTime(long tick) {
            this.tick = tick;
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            long ticks = in.littleEndian(8);
            long perSecond = NANOS_PER_SECOND / tick;
            return Instant.ofEpochSecond(Math.floorDiv(ticks, perSecond), Math.floorMod(ticks, perSecond) * tick);
        }

        /** Through {@code int64} nanoseconds, as ch-go does, so a time outside of them wraps to the same one. */
        @Override
        void write(RowBinaryOutput out, Object value) {
            Instant time = (Instant) value;
            out.littleEndian(isUnset(time) ? 0 : (time.getEpochSecond() * NANOS_PER_SECOND + time.getNano()) / tick, 8);
        }
    }

    private static final Instant UNSET = Instant.parse("0001-01-01T00:00:00Z");

    /** Go's zero time, which the driver stores as the epoch. */
    private static boolean isUnset(Instant time) {
        return time.equals(UNSET);
    }

    private static final class Items extends ColumnType {
        private final ColumnType type;

        Items(ColumnType type) {
            this.type = type;
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            int size = in.length();
            List<Object> items = new ArrayList<>(Math.min(size, 1024));
            for (int i = 0; i < size; i++) {
                items.add(type.read(in));
            }
            return items;
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            List<?> items = (List<?>) value;
            out.length(items.size());
            items.forEach(item -> type.write(out, item));
        }
    }

    private static final class Wholes extends ColumnType {
        @Override
        Object read(RowBinaryInput in) throws IOException {
            long[] values = new long[in.length()];
            for (int i = 0; i < values.length; i++) {
                values[i] = in.littleEndian(8);
            }
            return values;
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            long[] values = (long[]) value;
            out.length(values.length);
            for (long item : values) {
                out.littleEndian(item, 8);
            }
        }
    }

    private static final class Decimals extends ColumnType {
        @Override
        Object read(RowBinaryInput in) throws IOException {
            double[] values = new double[in.length()];
            for (int i = 0; i < values.length; i++) {
                values[i] = Double.longBitsToDouble(in.littleEndian(8));
            }
            return values;
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            double[] values = (double[]) value;
            out.length(values.length);
            for (double item : values) {
                out.littleEndian(Double.doubleToRawLongBits(item), 8);
            }
        }
    }

    private static final class Record extends ColumnType {
        private final List<ColumnType> types;

        Record(List<ColumnType> types) {
            this.types = types;
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            List<Object> values = new ArrayList<>(types.size());
            for (ColumnType type : types) {
                values.add(type.read(in));
            }
            return values;
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            List<?> values = (List<?>) value;
            for (int i = 0; i < types.size(); i++) {
                types.get(i).write(out, values.get(i));
            }
        }
    }

    /**
     * Written with its keys in byte order, the one {@code mapSort} gives. ClickHouse compares maps in the order their entries
     * were written, so where a map is part of a sorting key or a GROUP BY, the same entries in another order are another row.
     */
    private static final class Entries extends ColumnType {
        private record Entry(byte[] key, Object value) {}

        private final ColumnType keys;
        private final ColumnType values;

        Entries(ColumnType keys, ColumnType values) {
            this.keys = keys;
            this.values = values;
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            int size = in.length();
            Map<String, String> entries = new LinkedHashMap<>();
            for (int i = 0; i < size; i++) {
                String key = text(keys.read(in));
                entries.put(key, text(values.read(in)));
            }
            return entries;
        }

        @Override
        void write(RowBinaryOutput out, Object value) {
            Map<?, ?> map = value == null ? Map.of() : (Map<?, ?>) value;
            Entry[] entries = map.entrySet().stream().map(entry -> new Entry(utf8(entry.getKey()), entry.getValue()))
                    .sorted((a, b) -> Arrays.compareUnsigned(a.key(), b.key())).toArray(Entry[]::new);
            out.length(entries.length);
            for (Entry entry : entries) {
                keys.write(out, entry.key());
                values.write(out, entry.value());
            }
        }
    }
}
