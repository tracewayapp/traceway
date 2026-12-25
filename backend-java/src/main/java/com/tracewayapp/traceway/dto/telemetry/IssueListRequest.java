package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.models.telemetry.search.IssueSearch;
import jakarta.validation.Valid;

/**
 * The issues of a project.
 *
 * @param searchType {@code issues}, {@code messages}, or anything else for both
 */
public record IssueListRequest(@Valid @JsonUnwrapped ListRequest list, String searchType, boolean includeArchived) {
    public IssueSearch filter() {
        return new IssueSearch(list.search(), searchType, includeArchived);
    }
}
