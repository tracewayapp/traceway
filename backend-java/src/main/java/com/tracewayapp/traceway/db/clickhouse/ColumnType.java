package com.tracewayapp.traceway.db.clickhouse;

import com.tracewayapp.traceway.db.Utf8Order;
import com.tracewayapp.traceway.util.TextPairs;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/**
 * A ClickHouse column type: how its values are read from the RowBinary format, one after another, and written in the Native
 * format, a whole column at a time.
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

    private final String name;

    ColumnType(String name) {
        this.name = name;
    }

    /** As ClickHouse writes it, such as {@code Map(String, UInt8)}. */
    final String name() {
        return name;
    }

    abstract Object read(RowBinaryInput in) throws IOException;

    /** The value of a whole column, for which a map is {@link TextPairs}: not every reader needs its texts as strings. */
    Object readColumn(RowBinaryInput in) throws IOException {
        return read(in);
    }

    /** Writes what goes before {@link #write}, and before all other values of the column when this type is nested in another. */
    void writePrefix(NativeOutput out) {}

    abstract void write(NativeOutput out, Object[] values);

    /** Whether {@link #join} is there for the type. */
    boolean canJoin() {
        return false;
    }

    /** Writes what several blocks have of a column as one block with the rows of all of them has it. */
    void join(NativeOutput out, List<InsertBlock.Values> blocks) {
        throw new UnsupportedOperationException(name);
    }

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
            case "String" -> new Text(name);
            case "FixedString" -> new FixedText(name, Integer.parseInt(args.getFirst()));
            case "LowCardinality" -> args.getFirst().equals("String") ? new RepeatedText(name) : of(args.getFirst());
            case "SimpleAggregateFunction" -> of(args.getLast());
            case "Nullable" -> new Nullable(name, (Plain) of(args.getFirst()));
            case "UInt8", "Bool" -> new Whole(name, 1, false);
            case "UInt16" -> new Whole(name, 2, false);
            case "UInt32" -> new Whole(name, 4, false);
            case "UInt64" -> new Whole(name, 8, false);
            case "Int8" -> new Whole(name, 1, true);
            case "Int16" -> new Whole(name, 2, true);
            case "Int32" -> new Whole(name, 4, true);
            case "Int64" -> new Whole(name, 8, true);
            case "Float32" -> new Single(name);
            case "Float64" -> new Decimal(name);
            case "UUID" -> new Id(name);
            case "Date" -> new Day(name, new Whole(name, 2, false));
            case "Date32" -> new Day(name, new Whole(name, 4, true));
            case "DateTime" -> new Time(name);
            case "DateTime64" -> new FineTime(name, TICK_NANOS[Integer.parseInt(args.getFirst())]);
            case "Array" -> switch (args.getFirst()) {
                case "Int64" -> new Wholes(name);
                case "Float64" -> new Decimals(name);
                default -> new Items(name, of(args.getFirst()));
            };
            case "Tuple" -> new Record(name, args.stream().map(ColumnType::elementType).map(ColumnType::of).toList());
            case "Map" -> new Entries(name, of(args.getFirst()), of(args.getLast()));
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

    /** Writes where each list ends among the items of all of them. */
    private static void writeEnds(NativeOutput out, IntStream sizes) {
        long end = 0;
        for (int size : sizes.toArray()) {
            end += size;
            out.littleEndian(end, 8);
        }
    }

    /** A type whose values stand on their own. The empty one is all zeros. */
    private abstract static class Plain extends ColumnType {
        private final int size;

        /** @param size the bytes of the empty value */
        Plain(String name, int size) {
            super(name);
            this.size = size;
        }

        final int size() {
            return size;
        }

        abstract void write(NativeOutput out, Object value);

        @Override
        final void write(NativeOutput out, Object[] values) {
            for (Object value : values) {
                write(out, value);
            }
        }

        @Override
        final boolean canJoin() {
            return true;
        }

        @Override
        final void join(NativeOutput out, List<InsertBlock.Values> blocks) {
            blocks.forEach(block -> out.bytes(block.bytes(), block.start(), block.end() - block.start()));
        }
    }

    private static final class Text extends Plain {
        Text(String name) {
            super(name, 1);
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return in.bytes(in.length());
        }

        @Override
        void write(NativeOutput out, Object value) {
            out.text(utf8(value));
        }
    }

    /** A text of which a column holds few different ones: it is sent once, and each value as its place among them. */
    static final class RepeatedText extends ColumnType {
        /** Of the format, as are the flags: the block brings its own texts, and has no others. */
        static final long VERSION = 1;
        private static final long FLAGS = 1 << 9 | 1 << 10;

        RepeatedText(String name) {
            super(name);
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return in.bytes(in.length());
        }

        @Override
        void writePrefix(NativeOutput out) {
            out.littleEndian(VERSION, 8);
        }

        @Override
        void write(NativeOutput out, Object[] values) {
            if (values.length == 0) {
                return;
            }
            Map<Object, Integer> places = new HashMap<>();
            NativeOutput texts = new NativeOutput();
            int[] place = new int[values.length];
            for (int i = 0; i < values.length; i++) {
                if (i > 0 && values[i] == values[i - 1]) {
                    place[i] = place[i - 1];
                    continue;
                }
                Integer known = places.putIfAbsent(key(values[i]), places.size());
                if (known == null) {
                    texts.text(utf8(values[i]));
                }
                place[i] = known == null ? places.size() - 1 : known;
            }
            write(out, texts, places.size(), place, place.length);
        }

        /** @param places of the values among the texts, {@code count} of them */
        static void write(NativeOutput out, NativeOutput texts, int differentTexts, int[] places, int count) {
            int width = differentTexts <= 1 << 8 ? 0 : differentTexts <= 1 << 16 ? 1 : 2;
            out.littleEndian(FLAGS | width, 8);
            out.littleEndian(differentTexts, 8);
            out.append(texts);
            out.littleEndian(count, 8);
            out.littleEndian(places, count, 1 << width);
        }

        @Override
        boolean canJoin() {
            return true;
        }

        @Override
        void join(NativeOutput out, List<InsertBlock.Values> blocks) {
            writePrefix(out);
            JoinedTexts texts = new JoinedTexts(blocks.stream().mapToInt(InsertBlock.Values::rows).sum());
            blocks.forEach(block -> texts.add(block.bytes(), block.start() + Long.BYTES));
            texts.writeTo(out);
        }

        /** Equal for equal texts, without encoding each of them. */
        private static Object key(Object value) {
            return switch (value) {
                case null -> "";
                case byte[] bytes -> ByteBuffer.wrap(bytes);
                default -> value.toString();
            };
        }
    }

    /** The values of several blocks, each of which brought its texts, as places among the texts of all. */
    private static final class JoinedTexts {
        private final TextDictionary texts = new TextDictionary();
        private final int[] places;
        private int count;

        JoinedTexts(int count) {
            this.places = new int[count];
        }

        /** Adds what {@link RepeatedText#write} wrote, and returns where it ends. */
        int add(byte[] block, int start) {
            NativeInput in = new NativeInput(block, start);
            int width = 1 << (in.littleEndian() & 0xff);
            int[] joined = new int[(int) in.littleEndian()];
            for (int i = 0; i < joined.length; i++) {
                int length = in.length();
                joined[i] = texts.place(block, in.at(), length);
                in.skip(length);
            }
            for (int left = (int) in.littleEndian(); left > 0; left--) {
                places[count++] = joined[in.littleEndian(width)];
            }
            return in.at();
        }

        void writeTo(NativeOutput out) {
            if (count > 0) {
                RepeatedText.write(out, texts.texts(), texts.count(), places, count);
            }
        }
    }

    private static final class FixedText extends Plain {
        FixedText(String name, int size) {
            super(name, size);
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return in.bytes(size());
        }

        @Override
        void write(NativeOutput out, Object value) {
            out.bytes(Arrays.copyOf(utf8(value), size()));
        }
    }

    private static final class Nullable extends ColumnType {
        private final Plain type;

        Nullable(String name, Plain type) {
            super(name);
            this.type = type;
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return in.littleEndian(1) == 0 ? type.read(in) : null;
        }

        @Override
        void write(NativeOutput out, Object[] values) {
            for (Object value : values) {
                out.littleEndian(value == null ? 1 : 0, 1);
            }
            byte[] empty = new byte[type.size()];
            for (Object value : values) {
                if (value == null) {
                    out.bytes(empty);
                } else {
                    type.write(out, value);
                }
            }
        }
    }

    /** Like the Go driver, a number that is too large for its column keeps its low bytes. */
    private static final class Whole extends Plain {
        private final boolean signed;

        Whole(String name, int size, boolean signed) {
            super(name, size);
            this.signed = signed;
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            long value = in.littleEndian(size());
            if (signed) {
                int unused = 64 - size() * 8;
                return value << unused >> unused;
            }
            return value >= 0 ? (Object) value : new BigInteger(Long.toUnsignedString(value));
        }

        @Override
        void write(NativeOutput out, Object value) {
            out.littleEndian(value instanceof Boolean flag ? (flag ? 1 : 0) : ((Number) value).longValue(), size());
        }
    }

    private static final class Single extends Plain {
        Single(String name) {
            super(name, 4);
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return (double) Float.intBitsToFloat((int) in.littleEndian(4));
        }

        @Override
        void write(NativeOutput out, Object value) {
            out.littleEndian(Float.floatToRawIntBits(((Number) value).floatValue()), 4);
        }
    }

    private static final class Decimal extends Plain {
        Decimal(String name) {
            super(name, 8);
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return Double.longBitsToDouble(in.littleEndian(8));
        }

        @Override
        void write(NativeOutput out, Object value) {
            out.littleEndian(Double.doubleToRawLongBits(((Number) value).doubleValue()), 8);
        }
    }

    private static final class Id extends Plain {
        Id(String name) {
            super(name, 16);
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return new UUID(in.littleEndian(8), in.littleEndian(8));
        }

        @Override
        void write(NativeOutput out, Object value) {
            UUID id = (UUID) value;
            out.littleEndian(id.getMostSignificantBits(), 8);
            out.littleEndian(id.getLeastSignificantBits(), 8);
        }
    }

    private static final class Day extends Plain {
        private final Whole days;

        Day(String name, Whole days) {
            super(name, days.size());
            this.days = days;
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return LocalDate.ofEpochDay((Long) days.read(in)).atStartOfDay(ZoneOffset.UTC).toInstant();
        }

        @Override
        void write(NativeOutput out, Object value) {
            days.write(out, ((Instant) value).atOffset(ZoneOffset.UTC).toLocalDate().toEpochDay());
        }
    }

    private static final class Time extends Plain {
        Time(String name) {
            super(name, 4);
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            return Instant.ofEpochSecond(in.littleEndian(4));
        }

        @Override
        void write(NativeOutput out, Object value) {
            Instant time = (Instant) value;
            out.littleEndian(isUnset(time) ? 0 : time.getEpochSecond(), 4);
        }
    }

    private static final class FineTime extends Plain {
        private final long tick;

        FineTime(String name, long tick) {
            super(name, 8);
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
        void write(NativeOutput out, Object value) {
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

        Items(String name, ColumnType type) {
            super(name);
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
        void writePrefix(NativeOutput out) {
            type.writePrefix(out);
        }

        @Override
        void write(NativeOutput out, Object[] values) {
            writeEnds(out, Arrays.stream(values).mapToInt(value -> ((List<?>) value).size()));
            type.write(out, Arrays.stream(values).flatMap(value -> ((List<?>) value).stream()).toArray());
        }
    }

    private static final class Wholes extends ColumnType {
        Wholes(String name) {
            super(name);
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            long[] values = new long[in.length()];
            for (int i = 0; i < values.length; i++) {
                values[i] = in.littleEndian(8);
            }
            return values;
        }

        @Override
        void write(NativeOutput out, Object[] values) {
            writeEnds(out, Arrays.stream(values).mapToInt(value -> ((long[]) value).length));
            for (Object value : values) {
                for (long item : (long[]) value) {
                    out.littleEndian(item, 8);
                }
            }
        }
    }

    private static final class Decimals extends ColumnType {
        Decimals(String name) {
            super(name);
        }

        @Override
        Object read(RowBinaryInput in) throws IOException {
            double[] values = new double[in.length()];
            for (int i = 0; i < values.length; i++) {
                values[i] = Double.longBitsToDouble(in.littleEndian(8));
            }
            return values;
        }

        @Override
        void write(NativeOutput out, Object[] values) {
            writeEnds(out, Arrays.stream(values).mapToInt(value -> ((double[]) value).length));
            for (Object value : values) {
                for (double item : (double[]) value) {
                    out.littleEndian(Double.doubleToRawLongBits(item), 8);
                }
            }
        }
    }

    private static final class Record extends ColumnType {
        private final List<ColumnType> types;

        Record(String name, List<ColumnType> types) {
            super(name);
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
        void writePrefix(NativeOutput out) {
            types.forEach(type -> type.writePrefix(out));
        }

        @Override
        void write(NativeOutput out, Object[] values) {
            for (int i = 0; i < types.size(); i++) {
                int element = i;
                types.get(i).write(out, Arrays.stream(values).map(value -> ((List<?>) value).get(element)).toArray());
            }
        }
    }

    /**
     * Written with its keys in byte order, the one {@code mapSort} gives. ClickHouse compares maps in the order their entries
     * were written, so where a map is part of a sorting key or a GROUP BY, the same entries in another order are another row.
     */
    private static final class Entries extends ColumnType {
        private final ColumnType keys;
        private final ColumnType values;

        Entries(String name, ColumnType keys, ColumnType values) {
            super(name);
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
        Object readColumn(RowBinaryInput in) throws IOException {
            if (!(keys instanceof Text || keys instanceof RepeatedText)
                    || !(values instanceof Text || values instanceof RepeatedText)) {
                return read(in);
            }
            int size = in.length();
            TextPairs entries = new TextPairs(Math.min(size, 1024));
            for (int i = 0; i < size; i++) {
                entries.add(in.bytes(in.length()), in.bytes(in.length()));
            }
            return entries;
        }

        @Override
        void writePrefix(NativeOutput out) {
            keys.writePrefix(out);
            values.writePrefix(out);
        }

        /** The rows of a resource share one map of its attributes, and most records of a program have the same keys. */
        @Override
        void write(NativeOutput out, Object[] maps) {
            int[] sizes = Arrays.stream(maps).mapToInt(map -> map == null ? 0 : ((Map<?, ?>) map).size()).toArray();
            Object[] allKeys = new Object[Arrays.stream(sizes).sum()];
            Object[] allValues = new Object[allKeys.length];
            Map<?, ?> last = Map.of();
            Object[] sorted = {};
            Object[] texts = {};
            int end = 0;
            for (int i = 0; i < maps.length; i++) {
                Map<?, ?> map = maps[i] == null ? Map.of() : (Map<?, ?>) maps[i];
                if (map != last) {
                    last = map;
                    if (map.size() != sorted.length || !map.keySet().containsAll(Arrays.asList(sorted))) {
                        sorted = map.keySet().stream().map(String.class::cast).sorted(Utf8Order::compare).toArray();
                    }
                    texts = Arrays.stream(sorted).map(map::get).toArray();
                }
                System.arraycopy(sorted, 0, allKeys, end, sizes[i]);
                System.arraycopy(texts, 0, allValues, end, sizes[i]);
                end += sizes[i];
            }
            writeEnds(out, Arrays.stream(sizes));
            keys.write(out, allKeys);
            values.write(out, allValues);
        }

        @Override
        boolean canJoin() {
            return keys instanceof RepeatedText && values instanceof Plain;
        }

        @Override
        void join(NativeOutput out, List<InsertBlock.Values> blocks) {
            writePrefix(out);
            int[] entries = new int[blocks.size()];
            int all = 0;
            for (int i = 0; i < entries.length; i++) {
                InsertBlock.Values block = blocks.get(i);
                NativeInput in = new NativeInput(block.bytes(), block.start() + Long.BYTES);
                long end = 0;
                for (int row = 0; row < block.rows(); row++) {
                    end = in.littleEndian();
                    out.littleEndian(all + end, 8);
                }
                entries[i] = (int) end;
                all = Math.addExact(all, entries[i]);
            }
            JoinedTexts joined = new JoinedTexts(all);
            int[] texts = new int[entries.length];
            for (int i = 0; i < entries.length; i++) {
                InsertBlock.Values block = blocks.get(i);
                int start = block.start() + Long.BYTES * (1 + block.rows());
                texts[i] = entries[i] == 0 ? start : joined.add(block.bytes(), start);
            }
            joined.writeTo(out);
            for (int i = 0; i < entries.length; i++) {
                InsertBlock.Values block = blocks.get(i);
                out.bytes(block.bytes(), texts[i], block.end() - texts[i]);
            }
        }
    }
}
