package com.tracewayapp.traceway.dto.overview;

import com.tracewayapp.traceway.dto.PageResponse;
import java.util.List;

/** One page of an organization's on-call pages, and how many are open in all. */
public record OverviewPagesResponse(List<OverviewPageResponse> data, int openPagesCount, PageResponse.PageInfo pagination) {}
