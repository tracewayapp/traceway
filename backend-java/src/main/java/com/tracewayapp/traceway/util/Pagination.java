package com.tracewayapp.traceway.util;

import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Max;
import com.tracewayapp.traceway.http.binding.Min;

import java.util.List;

/** {@code PaginationParams}, {@code Pagination}, {@code PaginatedResponse} and {@code paginationFromQuery}. */
public final class Pagination {
    private Pagination() {}

    /** The JSON body field {@code pagination} of the list endpoints: {@code binding:"min=1"}, pageSize at most 100. */
    public record Body(@Min(1) int page, @Min(1) @Max(100) int pageSize) {}

    public record Params(int page, int pageSize) {}

    public record Info(int page, int pageSize, long total, long totalPages) {}

    /** {@code PaginatedResponse[T]}: a null list is Go's nil slice. */
    public record Response<T>(List<T> data, Info pagination) {}

    /** {@code paginationFromQuery}: ?page= (default 1) and ?pageSize= (default 25, at most 100). */
    public static Params fromQuery(Ctx c) {
        int page = atoi(c.query("page", "1"));
        if (page < 1) {
            page = 1;
        }
        int pageSize = atoi(c.query("pageSize", "25"));
        if (pageSize < 1) {
            pageSize = 25;
        }
        if (pageSize > 100) {
            pageSize = 100;
        }
        return new Params(page, pageSize);
    }

    private static int atoi(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** {@code buildPagination}. */
    public static Info of(int page, int pageSize, long total) {
        long totalPages = total > 0 ? (total + pageSize - 1) / pageSize : 0;
        return new Info(page, pageSize, total, totalPages);
    }
}
