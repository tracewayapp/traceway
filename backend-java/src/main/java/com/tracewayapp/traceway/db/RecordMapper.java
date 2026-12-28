package com.tracewayapp.traceway.db;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.RowMapper;

/**
 * Maps rows to a record through its canonical constructor: {@code createdAt} reads the column {@code created_at}. Which
 * column goes where is worked out once for each query; Spring's SimplePropertyRowMapper looks it up again for every row, which
 * costs more than reading the rows.
 */
final class RecordMapper<T> {
    /** Queries with values in their text would add up. */
    private static final int MAX_PLANS = 1000;

    private final Class<T> type;
    private final MethodHandle constructor;
    private final ColumnValues values;
    private final Map<String, Plan> plans = new ConcurrentHashMap<>();

    RecordMapper(Class<T> type, ColumnValues values) {
        this.type = type;
        this.values = values;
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

    /** The column of each component, 0 for one that the query leaves out, and how it is read. */
    private record Plan(int[] columns, ColumnValues.Reader[] readers) {}

    /** A mapper for the rows of one run of a query. */
    RowMapper<T> forQuery(String sql) {
        return new RowMapper<>() {
            private Plan plan;

            @Override
            public T mapRow(ResultSet row, int number) throws SQLException {
                if (plan == null) {
                    plan = plan(sql, row);
                }
                return map(row, plan);
            }
        };
    }

    private T map(ResultSet row, Plan plan) throws SQLException {
        Object[] components = new Object[plan.columns.length];
        for (int i = 0; i < components.length; i++) {
            components[i] = plan.columns[i] == 0 ? null : plan.readers[i].read(row, plan.columns[i]);
        }
        return construct(components);
    }

    private Plan plan(String sql, ResultSet row) throws SQLException {
        Plan known = plans.get(sql);
        if (known != null) {
            return known;
        }
        ResultSetMetaData columns = row.getMetaData();
        List<String> labels = new ArrayList<>(columns.getColumnCount());
        for (int i = 1; i <= columns.getColumnCount(); i++) {
            labels.add(columns.getColumnLabel(i));
        }
        Plan plan = plan(labels);
        if (plans.size() < MAX_PLANS) {
            plans.put(sql, plan);
        }
        return plan;
    }

    private Plan plan(List<String> labels) {
        List<String> names = labels.stream().map(RecordMapper::comparable).toList();
        RecordComponent[] components = type.getRecordComponents();
        Plan plan = new Plan(new int[components.length], new ColumnValues.Reader[components.length]);
        for (int i = 0; i < components.length; i++) {
            RecordComponent component = components[i];
            plan.columns[i] = names.indexOf(comparable(component.getName())) + 1;
            if (plan.columns[i] == 0 && !nullable(component)) {
                throw new IllegalArgumentException("no column for " + type.getSimpleName() + "." + component.getName()
                        + " among " + labels);
            }
            plan.readers[i] = values.reader(component.getGenericType());
        }
        return plan;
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
        return component.getAnnotatedType().isAnnotationPresent(Nullable.class);
    }
}
