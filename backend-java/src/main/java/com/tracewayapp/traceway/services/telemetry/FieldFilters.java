package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.telemetry.FieldFilter;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.search.FieldCondition;
import com.tracewayapp.traceway.models.telemetry.search.FieldOperator;
import com.tracewayapp.traceway.models.telemetry.search.SearchField;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/** Reads the conditions a request puts on built-in fields. */
final class FieldFilters {
    private static final int MAX = 20;

    private FieldFilters() {}

    /** The conditions that have a place of their own in the request, where a field without any stands empty. */
    static <F extends SearchField> List<FieldCondition<F>> own(F[] fields, List<FieldFilter> filters,
            Supplier<ApiException> refusal) {
        List<FieldCondition<F>> conditions = new ArrayList<>();
        for (FieldFilter filter : filters) {
            if (!filter.op().isEmpty() || !filter.value().isEmpty()) {
                conditions.add(read(fields, filter, refusal));
            }
        }
        return conditions;
    }

    /** The conditions of {@code fieldFilters}, each checked by the caller as it is read. */
    static <F extends SearchField> List<FieldCondition<F>> further(F[] fields, @Nullable List<@Nullable FieldFilter> filters,
            Supplier<ApiException> refusal, UnaryOperator<FieldCondition<F>> checked) {
        if (filters == null) {
            return List.of();
        }
        if (filters.size() > MAX) {
            throw ApiException.invalid("A search takes at most " + MAX + " filters on built-in fields.");
        }
        return filters.stream().map(filter -> {
            if (filter == null) {
                throw refusal.get();
            }
            return checked.apply(read(fields, filter, refusal));
        }).toList();
    }

    private static <F extends SearchField> FieldCondition<F> read(F[] fields, FieldFilter filter, Supplier<ApiException> refusal) {
        F field = Arrays.stream(fields).filter(known -> known.key().equals(filter.field())).findFirst().orElseThrow(refusal);
        FieldOperator operator = FieldOperator.of(filter.op())
                .filter(known -> !filter.value().isEmpty() && (field.takesSubstring() || !known.isSubstring()))
                .orElseThrow(refusal);
        return new FieldCondition<>(field, operator, filter.value());
    }
}
