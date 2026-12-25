package com.tracewayapp.traceway.dto;

import com.tracewayapp.traceway.models.telemetry.Page;
import java.util.List;

/** One page of a list, and how many there are. */
public record PageResponse<T>(List<T> data, PageInfo pagination) {
    public record PageInfo(long page, int pageSize, long total, long totalPages) {}

    public static <T> PageResponse<T> of(List<T> data, PageRequest page, long total) {
        long totalPages = total > 0 ? (total + page.pageSize() - 1) / page.pageSize() : 0;
        return new PageResponse<>(data, new PageInfo(page.page(), page.pageSize(), total, totalPages));
    }

    public static <T> PageResponse<T> of(Page<T> found, PageRequest page) {
        return of(found.rows(), page, found.total());
    }
}
