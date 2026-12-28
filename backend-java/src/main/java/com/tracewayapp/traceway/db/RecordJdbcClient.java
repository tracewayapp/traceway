package com.tracewayapp.traceway.db;

import java.sql.SQLType;
import java.sql.Types;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.KeyHolder;

/**
 * Spring's client, with the conventions of {@link ColumnValues} for parameters and results and with {@link RecordMapper} for
 * records. A component a query leaves out has to be {@code @Nullable}.
 */
final class RecordJdbcClient implements JdbcClient {
    private final JdbcClient client;
    private final ColumnValues values;
    private final Map<Class<?>, RecordMapper<?>> records = new ConcurrentHashMap<>();

    RecordJdbcClient(JdbcClient client, ColumnValues values) {
        this.client = client;
        this.values = values;
    }

    @Override
    public StatementSpec sql(String sql) {
        return new Statement(sql, client.sql(sql));
    }

    @SuppressWarnings("unchecked")
    private <T> RowMapper<T> rowMapper(String sql, Class<T> type) {
        if (type.isRecord()) {
            return (RowMapper<T>) records.computeIfAbsent(type, it -> new RecordMapper<>(it, values)).forQuery(sql);
        }
        ColumnValues.Reader column = values.reader(type);
        return (row, _) -> (T) column.read(row, 1);
    }

    private final class Statement implements StatementSpec {
        private final String sql;
        private final StatementSpec statement;

        Statement(String sql, StatementSpec statement) {
            this.sql = sql;
            this.statement = statement;
        }

        /** Several values stand for a list, as in {@code id IN (:ids)}. */
        private Object column(Object value) {
            return value instanceof Collection<?> several ? several.stream().map(values::toColumn).toList() : values.toColumn(value);
        }

        @Override
        public StatementSpec param(Object value) {
            statement.param(column(value));
            return this;
        }

        @Override
        public StatementSpec param(int position, Object value) {
            statement.param(position, column(value));
            return this;
        }

        /** The driver is told that a value is missing; Spring would first ask it for the type of the column. */
        @Override
        public StatementSpec param(String name, Object value) {
            if (value == null) {
                statement.param(name, null, Types.NULL);
            } else {
                statement.param(name, column(value));
            }
            return this;
        }

        @Override
        public StatementSpec param(int position, Object value, int sqlType) {
            statement.param(position, column(value), sqlType);
            return this;
        }

        @Override
        public StatementSpec param(int position, Object value, SQLType sqlType) {
            statement.param(position, column(value), sqlType);
            return this;
        }

        @Override
        public StatementSpec param(String name, Object value, int sqlType) {
            statement.param(name, column(value), sqlType);
            return this;
        }

        @Override
        public StatementSpec param(String name, Object value, SQLType sqlType) {
            statement.param(name, column(value), sqlType);
            return this;
        }

        @Override
        public StatementSpec params(Object... values) {
            return params(Arrays.asList(values));
        }

        @Override
        public StatementSpec params(List<?> values) {
            values.forEach(this::param);
            return this;
        }

        @Override
        public StatementSpec params(Map<String, ?> values) {
            values.forEach(this::param);
            return this;
        }

        @Override
        public StatementSpec paramSource(Object values) {
            throw new UnsupportedOperationException("the values of an object are not converted");
        }

        @Override
        public StatementSpec paramSource(SqlParameterSource values) {
            throw new UnsupportedOperationException("the values of a source are not converted");
        }

        @Override
        public BatchSpec batch() {
            throw new UnsupportedOperationException("the values of a batch are not converted");
        }

        @Override
        public <T> MappedQuerySpec<T> query(Class<T> type) {
            return new Results<>(statement.query(rowMapper(sql, type)));
        }

        @Override
        public <T> MappedQuerySpec<T> query(RowMapper<T> mapper) {
            return new Results<>(statement.query(mapper));
        }

        @Override
        public ResultQuerySpec query() {
            return statement.query();
        }

        @Override
        public void query(RowCallbackHandler rows) {
            statement.query(rows);
        }

        @Override
        public <T> T query(ResultSetExtractor<T> rows) {
            return statement.query(rows);
        }

        @Override
        public int update() {
            return statement.update();
        }

        @Override
        public int update(KeyHolder keys) {
            return statement.update(keys);
        }

        @Override
        public int update(KeyHolder keys, String... columns) {
            return statement.update(keys, columns);
        }

        @Override
        public StatementSpec withFetchSize(int rows) {
            statement.withFetchSize(rows);
            return this;
        }

        @Override
        public StatementSpec withMaxRows(int rows) {
            statement.withMaxRows(rows);
            return this;
        }

        @Override
        public StatementSpec withQueryTimeout(int seconds) {
            statement.withQueryTimeout(seconds);
            return this;
        }
    }

    private record Results<T>(MappedQuerySpec<T> rows) implements MappedQuerySpec<T> {
        /** SQLite has one connection, which a stream nobody closes would never give back. */
        @Override
        public Stream<T> stream() {
            throw new UnsupportedOperationException("a stream keeps its connection until it is closed: read a list");
        }

        @Override
        public List<T> list() {
            return rows.list();
        }
    }
}
