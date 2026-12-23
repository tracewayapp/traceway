package com.tracewayapp.traceway.mcp.tools;

/** Which page of a list this is. */
record Pagination(
        long page,
        long pageSize,
        long total,
        long totalPages) {}
