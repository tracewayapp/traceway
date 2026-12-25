package com.tracewayapp.traceway.dto.overview;

import com.tracewayapp.traceway.dto.PageResponse;
import java.util.List;

/** One page of an organization's issues. {@code partial} says that a project could not be read. */
public record OverviewIssuesResponse(List<OverviewIssueResponse> data, PageResponse.PageInfo pagination, boolean partial) {}
