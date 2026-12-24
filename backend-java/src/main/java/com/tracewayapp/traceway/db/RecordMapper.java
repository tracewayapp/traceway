package com.tracewayapp.traceway.db;

import java.lang.annotation.Annotation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.jdbi.v3.core.config.ConfigRegistry;
import org.jdbi.v3.core.mapper.ColumnMapper;
import org.jdbi.v3.core.mapper.NoSuchMapperException;
import org.jdbi.v3.core.mapper.RowMapper;
import org.jdbi.v3.core.mapper.RowMapperFactory;
import org.jdbi.v3.core.statement.StatementContext;

/**
 * Maps rows to a record through its canonical constructor: {@code createdAt} reads the column {@code created_at}. Which
 * column goes where is worked out once for each list of columns a query returns; JDBI's own ConstructorMapper does it again
 * for every execution, which cost more than reading the rows.
 */
final class RecordMapper<T> implements RowMapper<T> {
    private final Class<T> type;
    private final MethodHandle constructor;
    private final Map<List<String>, RowMapper<T>> plans = new ConcurrentHashMap<>();

    RecordMapper(Class<T> type) {
        this.type = type;
        RecordComponent[] components = type.getRecordComponents();
        try {
            Constructor<T> canonical = type.getDeclaredConstructor(
                    Arrays.stream(components).map(RecordComponent::getType).toArray(Class<?>[]::new));
            canonical.setAccessible(true);
            constructor = MethodHandles.lookup().unreflectConstructor(canonical)
                    .asSpreader(Object[].class, components.length)
                    .asType(MethodType.methodType(Object.class, Object[].class));
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("cannot construct " + type.getName(), e);
        }
    }

    /** A mapper for every record type. */
    static RowMapperFactory factory() {
        Map<Type, RowMapper<?>> mappers = new ConcurrentHashMap<>();
        return (Type type, ConfigRegistry config) -> type instanceof Class<?> c && c.isRecord()
                ? Optional.of(mappers.computeIfAbsent(c, _ -> new RecordMapper<>(c))) : Optional.empty();
    }

    @Override
    public T map(ResultSet row, StatementContext context) throws SQLException {
        return specialize(row, context).map(row, context);
    }

    @Override
    public RowMapper<T> specialize(ResultSet rows, StatementContext context) throws SQLException {
        ResultSetMetaData columns = rows.getMetaData();
        List<String> labels = new ArrayList<>(columns.getColumnCount());
        for (int i = 1; i <= columns.getColumnCount(); i++) {
            labels.add(columns.getColumnLabel(i));
        }
        RowMapper<T> plan = plans.get(labels);
        if (plan == null) {
            plan = plan(labels, context);
            plans.put(List.copyOf(labels), plan);
        }
        return plan;
    }

    private RowMapper<T> plan(List<String> labels, StatementContext context) {
        List<String> names = labels.stream().map(RecordMapper::comparable).toList();
        RecordComponent[] components = type.getRecordComponents();
        int[] positions = new int[components.length];
        ColumnMapper<?>[] mappers = new ColumnMapper<?>[components.length];
        for (int i = 0; i < components.length; i++) {
            RecordComponent component = components[i];
            positions[i] = names.indexOf(comparable(component.getName())) + 1;
            if (positions[i] == 0 && !nullable(component)) {
                throw new IllegalArgumentException("no column for " + type.getSimpleName() + "." + component.getName()
                        + " among " + labels);
            }
            mappers[i] = context.findColumnMapperFor(component.getGenericType()).orElseThrow(
                    () -> new NoSuchMapperException("no column mapper for " + component.getGenericType()));
        }
        return (row, ctx) -> {
            Object[] values = new Object[positions.length];
            for (int i = 0; i < positions.length; i++) {
                values[i] = positions[i] == 0 ? null : mappers[i].map(row, positions[i], ctx);
            }
            return construct(values);
        };
    }

    @SuppressWarnings("unchecked")
    private T construct(Object[] values) {
        try {
            return (T) (Object) constructor.invokeExact(values);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("cannot construct " + type.getName(), e);
        }
    }

    private static String comparable(String name) {
        return name.replace("_", "").toLowerCase(Locale.ROOT);
    }

    private static boolean nullable(RecordComponent component) {
        for (Annotation annotation : component.getAnnotations()) {
            if (annotation.annotationType().getSimpleName().equals("Nullable")) {
                return true;
            }
        }
        return false;
    }
}
