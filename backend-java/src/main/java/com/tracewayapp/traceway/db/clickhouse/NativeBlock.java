package com.tracewayapp.traceway.db.clickhouse;

import com.tracewayapp.traceway.db.Utf8Order;
import com.tracewayapp.traceway.util.Slice;
import com.tracewayapp.traceway.util.TextPairs;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A block of the Native format whose values are written straight into its columns, without an object for each. It holds the same
 * bytes as {@link InsertStatement#encode} makes of the same rows. After {@link #clear} it takes the rows of the next insert into
 * the buffers it has.
 *
 * <p>The columns are declared in the order of the insert, each with the type its values are written for.
 */
public final class NativeBlock {
    private static final int KEPT_BYTES = 8 << 20;

    private final InsertStatement insert;
    private final Map<String, ColumnType> types;
    private final List<Column> columns = new ArrayList<>();
    private Partition.Guard guard;
    private Partition.TooManyPartitionsException refusal;

    /** The table has a column of another type, so its rows have to be written value by value. */
    public static final class OtherTypeException extends Exception {
        private static final long serialVersionUID = 1L;

        OtherTypeException(String column) {
            super("the column " + column + " has another type");
        }
    }

    public NativeBlock(InsertStatement insert, Map<String, ColumnType> types) {
        this.insert = insert;
        this.types = types;
        clear();
    }

    public Numbers numbers(String type, int bytes) throws OtherTypeException {
        return add(new Numbers(bytes), type);
    }

    public Ids ids() throws OtherTypeException {
        return add(new Ids(), "UUID");
    }

    public Texts texts() throws OtherTypeException {
        return add(new Texts(), "String");
    }

    public RepeatedTexts repeatedTexts() throws OtherTypeException {
        return add(new RepeatedTexts(), "LowCardinality(String)");
    }

    public TextMaps textMaps() throws OtherTypeException {
        return add(new TextMaps(), "Map(LowCardinality(String), String)");
    }

    private <C extends Column> C add(C column, String type) throws OtherTypeException {
        String name = insert.columns().get(columns.size());
        ColumnType actual = types.get(name);
        if (actual == null || !actual.name().equals(type)) {
            throw new OtherTypeException(name);
        }
        columns.add(column);
        return column;
    }

    /** Counts the partition of a row, see {@link Partition}. When they are too many, no block comes of the rows. */
    public void inPartition(long unsignedNanos) {
        if (guard == null || refusal != null) {
            return;
        }
        try {
            guard.add(unsignedNanos);
        } catch (Partition.TooManyPartitionsException e) {
            refusal = e;
        }
    }

    /** Whether the rows are in no more partitions than one insert may touch. */
    public boolean fits() {
        return refusal == null;
    }

    public void clear() {
        guard = insert.partition() == null ? null : insert.partition().new Guard();
        refusal = null;
        columns.forEach(Column::clear);
    }

    /** Whether the buffers have grown so much that another block should take the next rows. */
    public boolean isLarge() {
        return columns.stream().mapToLong(Column::size).sum() > KEPT_BYTES;
    }

    public InsertBlock toInsertBlock(int rows) {
        if (refusal != null) {
            throw refusal;
        }
        long size = 0;
        for (Column column : columns) {
            size += column.size() + 128;
        }
        NativeOutput out = new NativeOutput(Math.toIntExact(size));
        out.length(columns.size());
        out.length(rows);
        int[] starts = new int[columns.size()];
        int[] ends = new int[columns.size()];
        for (int i = 0; i < columns.size(); i++) {
            String name = insert.columns().get(i);
            out.heading(name, types.get(name));
            starts[i] = out.size();
            columns.get(i).writeTo(out);
            ends[i] = out.size();
        }
        return new InsertBlock(out.toByteArray(), rows, starts, ends);
    }

    private abstract static class Column {
        abstract void writeTo(NativeOutput out);

        abstract void clear();

        /** About how many bytes the values take. */
        abstract long size();
    }

    /** Numbers of a fixed size, and times, which are stored as such. */
    public static final class Numbers extends Column {
        private final int bytes;
        private final NativeOutput values = new NativeOutput();

        private Numbers(int bytes) {
            this.bytes = bytes;
        }

        public void add(long value) {
            values.littleEndian(value, bytes);
        }

        @Override
        void writeTo(NativeOutput out) {
            out.append(values);
        }

        @Override
        void clear() {
            values.clear();
        }

        @Override
        long size() {
            return values.size();
        }
    }

    public static final class Ids extends Column {
        private final NativeOutput values = new NativeOutput();

        private Ids() {}

        public void add(UUID value) {
            values.littleEndian(value.getMostSignificantBits(), 8);
            values.littleEndian(value.getLeastSignificantBits(), 8);
        }

        public void add(UUID value, int times) {
            int start = values.size();
            add(value);
            values.repeat(start, times - 1);
        }

        @Override
        void writeTo(NativeOutput out) {
            out.append(values);
        }

        @Override
        void clear() {
            values.clear();
        }

        @Override
        long size() {
            return values.size();
        }
    }

    public static final class Texts extends Column {
        private final NativeOutput values = new NativeOutput();
        private final PairOrders orders = new PairOrders(true);
        private final NativeOutput json = new NativeOutput(256);

        private Texts() {}

        public void add(Slice value) {
            values.text(value.bytes(), value.offset(), value.length());
        }

        public void add(String value, int times) {
            int start = values.size();
            values.text(value.getBytes(StandardCharsets.UTF_8));
            values.repeat(start, times - 1);
        }

        /** The bytes in hex. */
        public void addHex(Slice value) {
            values.hex(value.bytes(), value.offset(), value.length());
        }

        /** The JSON of {@link com.tracewayapp.traceway.json.ComparedJson} for the map. */
        public void addJson(TextPairs map) {
            PairOrders.Order order = orders.of(map);
            json.clear();
            json.littleEndian('{', 1);
            for (int i = 0; i < order.size(); i++) {
                int pair = order.pair(i);
                if (i > 0) {
                    json.littleEndian(',', 1);
                }
                json.quoted(map.keyText(pair), map.keyOffset(pair), map.keyLength(pair));
                json.littleEndian(':', 1);
                json.quoted(map.valueText(pair), map.valueOffset(pair), map.valueLength(pair));
            }
            json.littleEndian('}', 1);
            values.length(json.size());
            values.append(json);
        }

        @Override
        void writeTo(NativeOutput out) {
            out.append(values);
        }

        @Override
        void clear() {
            values.clear();
            orders.clear();
        }

        @Override
        long size() {
            return values.size();
        }
    }

    /** Texts of which there are few different ones: each is sent once, and the values are places among them. */
    public static final class RepeatedTexts extends Column {
        private final TextDictionary texts = new TextDictionary();
        private int[] places = new int[256];
        private int count;

        private RepeatedTexts() {}

        public void add(Slice value) {
            addPlace(texts.place(value.bytes(), value.offset(), value.length()));
        }

        public void add(String value, int times) {
            add(value.getBytes(StandardCharsets.UTF_8), times);
        }

        public void add(byte[] value, int times) {
            addPlace(texts.place(value, 0, value.length));
            repeat(1, times - 1);
        }

        private void addPlace(int place) {
            reserve(1);
            places[count++] = place;
        }

        private void repeat(int length, int times) {
            reserve(Math.multiplyExact(length, times));
            int start = count - length;
            for (int i = 0; i < times; i++) {
                System.arraycopy(places, start, places, count, length);
                count += length;
            }
        }

        private void reserve(int more) {
            if (places.length - count < more) {
                places = Arrays.copyOf(places, Math.max(Math.addExact(count, more), 2 * places.length));
            }
        }

        @Override
        void writeTo(NativeOutput out) {
            out.littleEndian(ColumnType.RepeatedText.VERSION, 8);
            writeValues(out);
        }

        private void writeValues(NativeOutput out) {
            if (count > 0) {
                ColumnType.RepeatedText.write(out, texts.texts(), texts.count(), places, count);
            }
        }

        @Override
        void clear() {
            texts.clear();
            count = 0;
        }

        @Override
        long size() {
            return texts.texts().size() + 4L * count;
        }
    }

    /** Maps of texts. Each is written in the order of its keys; of a key that came twice the last value counts. */
    public static final class TextMaps extends Column {
        private final NativeOutput ends = new NativeOutput();
        private final RepeatedTexts keys = new RepeatedTexts();
        private final NativeOutput values = new NativeOutput();
        private final PairOrders orders = new PairOrders(false);

        private TextMaps() {}

        public void add(TextPairs map) {
            PairOrders.Order order = orders.of(map);
            int[] places = order.places();
            if (order.size() > 0 && places[0] < 0) {
                for (int i = 0; i < order.size(); i++) {
                    int pair = order.pair(i);
                    places[i] = keys.texts.place(map.keyText(pair), map.keyOffset(pair), map.keyLength(pair));
                }
            }
            for (int i = 0; i < order.size(); i++) {
                int pair = order.pair(i);
                keys.addPlace(places[i]);
                values.text(map.valueText(pair), map.valueOffset(pair), map.valueLength(pair));
            }
            ends.littleEndian(keys.count, 8);
        }

        /** @param map null for one without entries */
        public void add(Map<String, String> map, int times) {
            int start = values.size();
            int size = map == null ? 0 : map.size();
            if (size > 0) {
                map.entrySet().stream().sorted(Map.Entry.comparingByKey(Utf8Order::compare)).forEach(entry -> {
                    keys.add(entry.getKey(), 1);
                    values.text(entry.getValue().getBytes(StandardCharsets.UTF_8));
                });
                values.repeat(start, times - 1);
                keys.repeat(size, times - 1);
            }
            for (int left = times - 1; left >= 0; left--) {
                ends.littleEndian(keys.count - (long) left * size, 8);
            }
        }

        @Override
        void writeTo(NativeOutput out) {
            out.littleEndian(ColumnType.RepeatedText.VERSION, 8);
            out.append(ends);
            keys.writeValues(out);
            out.append(values);
        }

        @Override
        void clear() {
            ends.clear();
            keys.clear();
            values.clear();
            orders.clear();
        }

        @Override
        long size() {
            return ends.size() + keys.size() + values.size();
        }
    }
}
