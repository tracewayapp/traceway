package com.tracewayapp.traceway.db.clickhouse;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.StoredRow;
import com.tracewayapp.traceway.json.EncodedJson;
import com.tracewayapp.traceway.util.TextPairs;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * A result, one row at a time: {@link #next} moves to a row and the getters read its columns. An aggregate over no rows and a
 * column that is NULL read as empty text, 0 or null, as each getter says.
 */
public final class ResultRows implements StoredRow, AutoCloseable {
    private final InputStream source;
    private final RowBinaryInput in;
    private final ColumnType[] types;
    private final Map<String, Integer> positions;
    private final Object[] row;

    /** Reads the header of an answer in the RowBinaryWithNamesAndTypes format. */
    public ResultRows(InputStream source) throws IOException {
        this.source = source;
        this.in = new RowBinaryInput(source);
        int columns = in.atEnd() ? 0 : in.length();
        this.positions = HashMap.newHashMap(columns);
        this.types = new ColumnType[columns];
        this.row = new Object[columns];
        for (int i = 0; i < columns; i++) {
            positions.putIfAbsent(name(), i);
        }
        for (int i = 0; i < columns; i++) {
            types[i] = ColumnType.of(name());
        }
    }

    private String name() throws IOException {
        return new String(in.bytes(in.length()), StandardCharsets.UTF_8);
    }

    public boolean next() throws IOException {
        if (in.atEnd()) {
            return false;
        }
        for (int i = 0; i < types.length; i++) {
            row[i] = types[i].readColumn(in);
        }
        return true;
    }

    private Object value(String column) {
        Integer position = positions.get(column);
        if (position == null) {
            throw new IllegalArgumentException("the result has no column " + column);
        }
        return row[position];
    }

    /** The first column, for a query that selects one value. */
    public long firstNumber() {
        return row[0] instanceof Number number ? number.longValue() : 0;
    }

    public boolean isNull(String column) {
        return value(column) == null;
    }

    @Override
    public String text(String column) {
        Object value = value(column);
        return value == null ? "" : ColumnType.text(value);
    }

    public byte[] bytes(String column) {
        return (byte[]) value(column);
    }

    /** A fraction loses its decimals. */
    @Override
    public long number(String column) {
        return value(column) instanceof Number number ? number.longValue() : 0;
    }

    public int integer(String column) {
        return (int) number(column);
    }

    @Override
    public double decimal(String column) {
        return value(column) instanceof Number number ? number.doubleValue() : 0;
    }

    public boolean flag(String column) {
        return number(column) != 0;
    }

    public Instant time(String column) {
        return (Instant) value(column);
    }

    @Override
    public UUID uuid(String column) {
        return value(column) instanceof UUID id ? id : null;
    }

    /**
     * A Map column, or a text column holding a JSON object. A text without entries is null, as the Go server reads it, and so is
     * one that cannot be read; a Map column is never null.
     */
    @SuppressWarnings("unchecked")
    public Map<String, String> map(String column) {
        Object value = value(column);
        if (value instanceof TextPairs pairs) {
            Map<String, String> entries = LinkedHashMap.newLinkedHashMap(pairs.count());
            for (int i = 0; i < pairs.count(); i++) {
                entries.put(pairs.key(i), pairs.value(i));
            }
            return entries;
        }
        if (value instanceof Map<?, ?> entries) {
            return (Map<String, String>) entries;
        }
        try {
            Map<String, String> map = Database.stringMap(text(column));
            return map == null || map.isEmpty() ? null : map;
        } catch (IllegalStateException e) {
            return null;
        }
    }

    /** A Map column with texts, as the object that {@link #map} is in JSON. */
    public EncodedJson json(String column) {
        return EncodedJson.of((TextPairs) value(column));
    }

    /** A comma-separated list without its empty entries. */
    public List<String> csv(String column) {
        return Arrays.stream(text(column).split(",")).filter(entry -> !entry.isEmpty()).toList();
    }

    /** An array of text. */
    public List<String> texts(String column) {
        return list(column, ColumnType::text);
    }

    /** An array of Float64. */
    public double[] decimals(String column) {
        return (double[]) value(column);
    }

    /** An array of Int64. */
    public long[] numbers(String column) {
        return (long[]) value(column);
    }

    public <T> List<T> list(String column, Function<Object, T> convert) {
        List<?> items = (List<?>) value(column);
        List<T> converted = new ArrayList<>(items.size());
        items.forEach(item -> converted.add(convert.apply(item)));
        return converted;
    }

    @Override
    public void close() throws IOException {
        source.close();
    }
}
