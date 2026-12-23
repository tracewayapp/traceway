package com.tracewayapp.traceway.util;

import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.GoType;
import com.tracewayapp.traceway.http.binding.Max;
import com.tracewayapp.traceway.http.binding.Min;

import java.util.List;

/** {@code PaginationParams}, {@code Pagination}, {@code PaginatedResponse} and {@code paginationFromQuery}. */
public final class Pagination {
    private Pagination() {}

    /** The JSON body field {@code pagination} of the list endpoints: {@code binding:"min=1"}, pageSize at most 100. */
    public record Body(@GoType("int") @Min(1) long page, @Min(1) @Max(100) int pageSize) {
        public long offset() {
            return (page - 1) * pageSize;
        }
    }

    public record Params(long page, int pageSize) {
        public long offset() {
            return (page - 1) * pageSize;
        }
    }

    public record Info(long page, int pageSize, long total, long totalPages) {}

    /** {@code PaginatedResponse[T]}: a null list is Go's nil slice. */
    public record Response<T>(List<T> data, Info pagination) {}

    /** {@code paginationFromQuery}: ?page= (default 1) and ?pageSize= (default 25, at most 100). */
    public static Params fromQuery(Ctx c) {
        long page = Math.max(1, number(c.query("page", "1")));
        long pageSize = number(c.query("pageSize", "25"));
        return new Params(page, pageSize < 1 ? 25 : (int) Math.min(pageSize, 100));
    }

    /** What {@code strconv.Atoi} returns beside its error: the nearest number for one out of range, else 0. */
    private static long number(String text) {
        try {
            return GoInt.parse(text, 10);
        } catch (GoInt.NumberException e) {
            return e.nearest();
        }
    }

    /** {@code buildPagination}. */
    public static Info of(long page, int pageSize, long total) {
        long totalPages = total > 0 ? (total + pageSize - 1) / pageSize : 0;
        return new Info(page, pageSize, total, totalPages);
    }
}
